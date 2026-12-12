@file:OptIn(ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package org.julsz.smnt

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

// Accepts both "150.00" and locale-formatted "150,00" (e.g. Polish keyboards/locale
// produce a comma decimal separator, but the display defaults are formatted with it too).
private fun String.toAmountOrNull(): Double? = trim().replace(',', '.').toDoubleOrNull()

// Groups the raw digits into 3s for readability, e.g. "+48 123 456 789" instead of "+48123456789".
private fun formatPhone(countryCode: String?, number: String?): String? {
    val digits = number?.filter { it.isDigit() }?.ifBlank { null } ?: return null
    val grouped = digits.chunked(3).joinToString(" ")
    return listOfNotNull(countryCode?.let { "+$it" }, grouped).joinToString(" ")
}

// ─── Status colors ────────────────────────────────────────────────────────────

private val STATUS_PALETTE: Map<String, Pair<Color, Color>> = mapOf(
    "pending"     to (Color(0xFFFFF9C4) to Color(0xFFE65100)),
    "confirmed"   to (Color(0xFFBBDEFB) to Color(0xFF0D47A1)),
    "checked_in"  to (Color(0xFFC8E6C9) to Color(0xFF1B5E20)),
    "checked_out" to (Color(0xFFEEEEEE) to Color(0xFF424242)),
    "cancelled"   to (Color(0xFFFFCDD2) to Color(0xFFB71C1C)),
    "no_show"     to (Color(0xFFE1BEE7) to Color(0xFF4A148C)),
)

private val RESERVATION_STATUSES = listOf(
    "pending", "confirmed", "checked_in", "checked_out", "cancelled", "no_show"
)

// Teal, distinct from the pale-yellow "pending" status highlight it sits next to.
private val HOLIDAY_COLOR = Color(0xFF80CBC4)

private enum class ResView { Calendar, Timeline, Availability }
private enum class TimelineScale { Continuous, Center, Month, Year }

// A request to scroll ("teleport") the active view to a date. `seq` makes repeated
// requests for the same date distinct, and lets a freshly composed view skip a stale one.
private data class JumpRequest(val date: LocalDate, val seq: Int)

// Continuous timeline: a fixed-size sliding window of days. When the scroll nears an
// edge the window slides by CONT_CHUNK days and the scroll offset is shifted by the same
// amount, so the total width never changes and the view doesn't jump.
private const val CONT_WINDOW = 540
private const val CONT_BACK   = 180   // days before the anchor date when (re)anchoring
private const val CONT_CHUNK  = 120
private const val CONT_MARGIN = 60

private val BLOCK_COLOR = Color(0xFF607D8B)

private fun monthName(month: Int, locale: Locale): String =
    Month.of(month).getDisplayName(java.time.format.TextStyle.FULL_STANDALONE, locale)
        .replaceFirstChar { it.titlecase(locale) }
private enum class DragMode { Reservation, External, Block }

private fun GuestDto.fullName(): String =
    listOfNotNull(firstName?.takeIf { it.isNotBlank() }, lastName).joinToString(" ")

// ─── Calendar helpers (same pattern as price rules) ───────────────────────────

private data class RCalDay(val date: LocalDate, val inMonth: Boolean)

private fun buildResWeeks(year: Int, month: Int): List<List<RCalDay>> {
    val first = LocalDate.of(year, month, 1)
    val last  = first.with(TemporalAdjusters.lastDayOfMonth())
    val start = first.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val end   = last.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
    val weeks = mutableListOf<List<RCalDay>>()
    var ws = start
    while (!ws.isAfter(end)) {
        weeks += (0..6).map { i ->
            val d = ws.plusDays(i.toLong())
            RCalDay(d, d.monthValue == month && d.year == year)
        }
        ws = ws.plusWeeks(1)
    }
    return weeks
}

// ─── Entry point ──────────────────────────────────────────────────────────────

@Composable
fun ReservationsCalendarPage(
    client: HttpClient,
    hotel: UserHotelRoleDto,
    centerDays: Int = 30,
    noShowAfterDays: Int = 14,
    autoCheckOutAfterDays: Int = 3,
    timelineDayWidth: Float = 40f,
    onTimelineDayWidthChange: (Float) -> Unit = {},
    timelineRowHeight: Float = 34f,
    onTimelineRowHeightChange: (Float) -> Unit = {},
    timelineLabelWidth: Float = 96f,
    onTimelineLabelWidthChange: (Float) -> Unit = {},
    timelineShowRoomType: Boolean = true,
    onCreateInvoice: ((ReservationDto) -> Unit)? = null,
    onViewInvoice: ((InvoiceDto) -> Unit)? = null,
    readOnly: Boolean = false,
    compact: Boolean = false,
    onOpenSidebar: () -> Unit = {},
    // Standalone "Dostępność" pane: shows only the availability grid, no view toggle.
    availabilityOnly: Boolean = false
) {
    val scope = rememberCoroutineScope()

    var reservations by remember { mutableStateOf<List<ReservationDto>>(emptyList()) }
    var rooms        by remember { mutableStateOf<List<RoomDto>>(emptyList()) }
    var guests       by remember { mutableStateOf<List<GuestDto>>(emptyList()) }
    var priceRules   by remember { mutableStateOf<List<PriceRuleDto>>(emptyList()) }
    var roomBlocks   by remember { mutableStateOf<List<RoomBlockDto>>(emptyList()) }
    var holidays     by remember { mutableStateOf<List<HolidayDto>>(emptyList()) }
    var channelPayouts   by remember { mutableStateOf<List<ChannelPayoutDto>>(emptyList()) }
    var payoutOverrides  by remember { mutableStateOf(PayoutOverrides.EMPTY) }
    var loading      by remember { mutableStateOf(true) }
    val s        = LocalStrings.current
    val snackbar = LocalSnackbar.current
    var displayYear    by remember { mutableStateOf(LocalDate.now().year) }
    var displayMonth   by remember { mutableStateOf(LocalDate.now().monthValue) }
    var currentView    by remember { mutableStateOf(if (availabilityOnly) ResView.Availability else ResView.Timeline) }
    var timelineScale  by remember { mutableStateOf(TimelineScale.Continuous) }
    var jumpRequest    by remember { mutableStateOf<JumpRequest?>(null) }
    fun requestJump(date: LocalDate) {
        jumpRequest = JumpRequest(date, (jumpRequest?.seq ?: 0) + 1)
    }
    var showNewDialog         by remember { mutableStateOf(false) }
    var showNewExternalDialog by remember { mutableStateOf(false) }
    var showBlockDialog       by remember { mutableStateOf(false) }
    var blockSubmitting       by remember { mutableStateOf(false) }
    var dragMode          by remember { mutableStateOf(DragMode.Reservation) }
    var optionRes         by remember { mutableStateOf<ReservationDto?>(null) }
    var editReservation   by remember { mutableStateOf<ReservationDto?>(null) }
    var editBlock         by remember { mutableStateOf<RoomBlockDto?>(null) }
    var paymentsRes       by remember { mutableStateOf<ReservationDto?>(null) }
    var prefillRoom       by remember { mutableStateOf<RoomDto?>(null) }
    var prefillCheckIn    by remember { mutableStateOf("") }
    var prefillCheckOut   by remember { mutableStateOf("") }
    var hiddenStatuses    by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editGuestRes      by remember { mutableStateOf<ReservationDto?>(null) }
    var showBlockedDialog by remember { mutableStateOf(false) }
    val blockAction: () -> Unit = { showBlockedDialog = true }

    suspend fun loadData(showLoading: Boolean = true) {
        if (showLoading) loading = true
        try {
            reservations = client.get("$BASE_URL/api/reservations?hotelId=${hotel.hotelId}").body()
            rooms        = client.get("$BASE_URL/api/rooms?hotelId=${hotel.hotelId}").body<List<RoomDto>>()
                .filter { it.archivedAt == null }
            guests       = client.get("$BASE_URL/api/guests").body()
            priceRules   = client.get("$BASE_URL/api/hotels/${hotel.hotelId}/price-rules").body()
            roomBlocks   = client.get("$BASE_URL/api/room-blocks?hotelId=${hotel.hotelId}").body()
            holidays     = client.get("$BASE_URL/api/holidays?hotelId=${hotel.hotelId}").body()

            // For the payment dot: a channel reservation counts as paid once its monthly
            // payout is recorded. Best-effort — a failure here just leaves the dots as-is.
            try {
                channelPayouts  = client.get("$BASE_URL/api/channel-payouts?hotelId=${hotel.hotelId}").body()
                payoutOverrides = PayoutOverrides.from(
                    client.get("$BASE_URL/api/channel-payout-overrides?hotelId=${hotel.hotelId}").body()
                )
            } catch (_: Exception) {}

            val cutoff = LocalDate.now().minusDays(noShowAfterDays.toLong())
            val autoNoShow = reservations.filter { r ->
                r.status in setOf("pending", "confirmed") &&
                r.source != "external" &&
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
        } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) } finally { if (showLoading) loading = false }
    }

    LaunchedEffect(hotel.hotelId) { loadData() }
    // Compact (landscape phone) mode only has room for the timeline's own corner controls —
    // the month calendar view has no such slot, so force Timeline while compact.
    LaunchedEffect(compact) { if (compact && !availabilityOnly) currentView = ResView.Timeline }

    val settledChannelResIds = remember(reservations, channelPayouts, payoutOverrides) {
        settledChannelReservationIds(reservations, channelPayouts, payoutOverrides)
    }

    Column(Modifier.fillMaxSize()) {
        // ── Header ────────────────────────────────────────────────────────────
        val isTimeline   = currentView == ResView.Timeline
        val isContinuous = isTimeline && timelineScale == TimelineScale.Continuous
        val showNav = !(isTimeline && timelineScale == TimelineScale.Center)
        // Calendar view and the Year timeline step by year; everything else by month.
        val stepsByYear = currentView == ResView.Calendar || (isTimeline && timelineScale == TimelineScale.Year)
        // Views where picking a month scrolls to it rather than replacing what's shown.
        val monthJumps = currentView == ResView.Calendar ||
            (isTimeline && timelineScale in setOf(TimelineScale.Continuous, TimelineScale.Year))
        val periodLabel = when {
            currentView == ResView.Calendar -> "$displayYear"
            !isTimeline -> "${Month.of(displayMonth).getDisplayName(java.time.format.TextStyle.SHORT, s.locale)} $displayYear"
            timelineScale == TimelineScale.Center -> "±${centerDays}d"
            timelineScale == TimelineScale.Year -> "$displayYear"
            else -> "${Month.of(displayMonth).getDisplayName(java.time.format.TextStyle.SHORT, s.locale)} $displayYear"
        }
        val navBack: () -> Unit = {
            when {
                stepsByYear -> displayYear--
                displayMonth == 1 -> { displayMonth = 12; displayYear-- }
                else -> displayMonth--
            }
            if (isContinuous) requestJump(LocalDate.of(displayYear, displayMonth, 1))
        }
        val navForward: () -> Unit = {
            when {
                stepsByYear -> displayYear++
                displayMonth == 12 -> { displayMonth = 1; displayYear++ }
                else -> displayMonth++
            }
            if (isContinuous) requestJump(LocalDate.of(displayYear, displayMonth, 1))
        }
        val selectMonth: (Int) -> Unit = { m ->
            displayMonth = m
            if (monthJumps) requestJump(LocalDate.of(displayYear, m, 1))
        }
        val selectYear: (Int) -> Unit = { y ->
            displayYear = y
            if (isContinuous || currentView == ResView.Calendar) requestJump(LocalDate.of(y, displayMonth, 1))
        }
        // Month + year pickers ("teleport"); the ±N days scale has nothing to pick.
        val periodControl: @Composable () -> Unit = {
            if (!showNav) {
                Text(periodLabel, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            } else {
                PeriodPicker(
                    year = displayYear, month = displayMonth,
                    onMonthSelected = selectMonth, onYearSelected = selectYear
                )
            }
        }
        val viewToggle: @Composable () -> Unit = {
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                listOf(
                    ResView.Calendar     to s.viewCalendar,
                    ResView.Timeline     to s.viewTimeline
                ).forEach { (view, label) ->
                    val sel = currentView == view
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable { currentView = view }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(label, style = MaterialTheme.typography.labelMedium,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        // Compact (landscape phone): the whole header is replaced by corner buttons
        // drawn inside ReservationsTimelineView's own grid — see `compact` below.
        // The availability pane has no timeline corner controls, so it keeps its header.
        if (!compact || availabilityOnly) BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            val isNarrow = maxWidth < 560.dp
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Row 1: title + view toggle (+ nav on wide)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(if (availabilityOnly) s.viewAvailability else s.reservationsTitle,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold)
                        Text("${hotel.hotelName} · ${reservations.size} ${s.totalLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!availabilityOnly) viewToggle()
                        if (!isNarrow) {
                            Spacer(Modifier.width(4.dp))
                            if (showNav) {
                                IconButton(onClick = navBack, Modifier.size(32.dp)) {
                                    Text("◀", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                            periodControl()
                            if (showNav) {
                                IconButton(onClick = navForward, Modifier.size(32.dp)) {
                                    Text("▶", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                }
                // Row 2 (narrow only): navigation arrows + period label
                if (isNarrow) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (showNav) {
                            IconButton(onClick = navBack, Modifier.size(32.dp)) {
                                Text("◀", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        periodControl()
                        if (showNav) {
                            IconButton(onClick = navForward, Modifier.size(32.dp)) {
                                Text("▶", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
                // Last row: action buttons — horizontal scroll so they never stack vertically
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (readOnly) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(s.viewOnlyBadge, style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Button(
                        onClick = { if (readOnly) blockAction() else showNewDialog = true },
                        enabled = readOnly || rooms.isNotEmpty(),
                        contentPadding = if (isNarrow) PaddingValues(horizontal = 8.dp, vertical = 4.dp) else ButtonDefaults.ContentPadding
                    ) {
                        Text(s.newReservationBtn,
                            style = if (isNarrow) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(
                        onClick = { if (readOnly) blockAction() else showNewExternalDialog = true },
                        enabled = readOnly || rooms.isNotEmpty(),
                        contentPadding = if (isNarrow) PaddingValues(horizontal = 8.dp, vertical = 4.dp) else ButtonDefaults.ContentPadding
                    ) {
                        Text(s.newExternalBtn,
                            style = if (isNarrow) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(
                        onClick = { if (readOnly) blockAction() else showBlockDialog = true },
                        enabled = readOnly || rooms.isNotEmpty(),
                        contentPadding = if (isNarrow) PaddingValues(horizontal = 8.dp, vertical = 4.dp) else ButtonDefaults.ContentPadding
                    ) {
                        Text(s.blockRoomBtn,
                            style = if (isNarrow) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        // ── Content ───────────────────────────────────────────────────────────
        if (loading) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            val visibleReservations = remember(reservations, hiddenStatuses) {
                if (hiddenStatuses.isEmpty()) reservations
                else reservations.filter { it.status !in hiddenStatuses }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (currentView) {
                ResView.Calendar -> {
                val calendarLazyState = rememberLazyListState()
                // Month picker → scroll to that month (one item per month). A request made
                // before this view was composed is stale and ignored.
                var handledJumpSeq by remember { mutableStateOf(jumpRequest?.seq ?: 0) }
                LaunchedEffect(jumpRequest) {
                    val req = jumpRequest ?: return@LaunchedEffect
                    if (req.seq == handledJumpSeq) return@LaunchedEffect
                    handledJumpSeq = req.seq
                    calendarLazyState.scrollToItem(req.date.monthValue - 1)
                }
                LazyColumn(
                    state = calendarLazyState,
                    contentPadding = PaddingValues(bottom = 24.dp, end = 12.dp)
                ) {
                    (1..12).forEach { m ->
                        item(key = "month_${displayYear}_$m") {
                            ResMonthCalendar(
                                year         = displayYear,
                                month        = m,
                                reservations = visibleReservations,
                                holidays     = holidays,
                                settledChannelResIds = settledChannelResIds,
                                onResClick   = { optionRes = it }
                            )
                            if (m < 12) HorizontalDivider(Modifier.padding(vertical = 16.dp))
                            else Spacer(Modifier.height(16.dp))
                        }
                    }
                }
                AppVerticalScrollbar(
                    state    = calendarLazyState,
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                )
                }
                ResView.Timeline -> ReservationsTimelineView(
                    rooms            = rooms.sortedWith(compareBy({ it.number.toIntOrNull() ?: Int.MAX_VALUE }, { it.number })),
                    reservations     = reservations,
                    blocks           = roomBlocks,
                    holidays         = holidays,
                    settledChannelResIds = settledChannelResIds,
                    year             = displayYear,
                    month            = displayMonth,
                    scale            = timelineScale,
                    onScaleChange    = { timelineScale = it },
                    centerDays       = centerDays,
                    jumpRequest      = jumpRequest,
                    onVisibleMonthChange = { y, m ->
                        if (displayYear != y) displayYear = y
                        if (displayMonth != m) displayMonth = m
                    },
                    onEditRequest    = { optionRes = it },
                    onBlockClick     = { if (!readOnly) editBlock = it else blockAction() },
                    dragMode         = dragMode,
                    onDragModeChange = { dragMode = it },
                    hiddenStatuses         = hiddenStatuses,
                    onHiddenStatusesChange = { hiddenStatuses = it },
                    dayWidthPx          = timelineDayWidth,
                    onDayWidthPxChange  = onTimelineDayWidthChange,
                    rowHeightPx         = timelineRowHeight,
                    onRowHeightPxChange = onTimelineRowHeightChange,
                    labelWidthPx        = timelineLabelWidth,
                    onLabelWidthPxChange = onTimelineLabelWidthChange,
                    showRoomType        = timelineShowRoomType,
                    compact             = compact,
                    readOnly            = readOnly,
                    periodLabel         = periodLabel,
                    showNav             = showNav,
                    onNavBack           = navBack,
                    onNavForward        = navForward,
                    onOpenSidebar       = onOpenSidebar,
                    onNewReservation    = { if (readOnly) blockAction() else showNewDialog = true },
                    onNewExternal       = { if (readOnly) blockAction() else showNewExternalDialog = true },
                    onBlockRoom         = { if (readOnly) blockAction() else showBlockDialog = true },
                    onBlockRequest   = { room, cin, cout ->
                        if (readOnly) { blockAction() } else {
                            scope.launch {
                                try {
                                    client.post("$BASE_URL/api/room-blocks") {
                                        contentType(ContentType.Application.Json)
                                        setBody(CreateRoomBlockRequest(
                                            roomId   = room.id,
                                            fromDate = cin.toString(),
                                            toDate   = cout.toString(),
                                            reason   = null
                                        ))
                                    }
                                    loadData(showLoading = false)
                                } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                            }
                        }
                    },
                    onCreateRequest  = { room, cin, cout ->
                        if (readOnly) { blockAction() } else {
                            prefillRoom     = room
                            prefillCheckIn  = cin.toString()
                            prefillCheckOut = cout.toString()
                            showNewDialog   = true
                        }
                    },
                    onCreateExternalRequest = { room, cin, cout ->
                        if (readOnly) { blockAction() } else {
                            prefillRoom     = room
                            prefillCheckIn  = cin.toString()
                            prefillCheckOut = cout.toString()
                            showNewExternalDialog = true
                        }
                    }
                )
                ResView.Availability -> RoomAvailabilityView(
                    rooms        = rooms.sortedWith(compareBy({ it.number.toIntOrNull() ?: Int.MAX_VALUE }, { it.number })),
                    reservations = reservations,
                    blocks       = roomBlocks,
                    year         = displayYear,
                    month        = displayMonth,
                    onResClick   = { optionRes = it },
                    onBlockClick = { if (!readOnly) editBlock = it else blockAction() },
                    onFreeDayClick = { room, day ->
                        if (readOnly) { blockAction() } else {
                            prefillRoom     = room
                            prefillCheckIn  = day.toString()
                            prefillCheckOut = day.plusDays(1).toString()
                            showNewDialog   = true
                        }
                    }
                )
                }
            }
        }
    }

    // ── New Reservation dialog ─────────────────────────────────────────────────
    if (showNewDialog) {
        NewReservationDialog(
            hotel           = hotel,
            rooms           = rooms,
            guests          = guests,
            reservations    = reservations,
            blocks          = roomBlocks,
            priceRules      = priceRules,
            prefillRoom     = prefillRoom,
            prefillCheckIn  = prefillCheckIn,
            prefillCheckOut = prefillCheckOut,
            onDismiss = {
                showNewDialog = false
                prefillRoom = null; prefillCheckIn = ""; prefillCheckOut = ""
            },
            onConfirm = { req, pendingAdjustments ->
                scope.launch {
                    try {
                        val response = client.post("$BASE_URL/api/reservations") {
                            contentType(ContentType.Application.Json)
                            setBody(req)
                        }
                        if (!response.status.isSuccess()) {
                            snackbar.showSnackbar(
                                if (response.status == HttpStatusCode.Conflict) {
                                    val detail = runCatching { response.bodyAsText() }.getOrNull()
                                    if (detail.isNullOrBlank()) s.conflictError else detail
                                } else s.serverError(response.status)
                            )
                            return@launch
                        }
                        if (pendingAdjustments.isNotEmpty()) {
                            val created: ReservationDto = response.body()
                            pendingAdjustments.forEach { adj ->
                                try {
                                    client.post("$BASE_URL/api/reservations/${created.id}/price-adjustments") {
                                        contentType(ContentType.Application.Json)
                                        setBody(adj)
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                        showNewDialog = false
                        prefillRoom = null; prefillCheckIn = ""; prefillCheckOut = ""
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                }
            },
            onCreateGuest = { req ->
                try {
                    val created: GuestDto = client.post("$BASE_URL/api/guests") {
                        contentType(ContentType.Application.Json)
                        setBody(req)
                    }.body()
                    guests = guests + created
                    created
                } catch (e: Exception) {
                    scope.launch { snackbar.showSnackbar(s.friendlyError(e)) }
                    null
                }
            }
        )
    }

    // ── New External Reservation dialog ───────────────────────────────────────
    if (showNewExternalDialog) {
        NewExternalReservationDialog(
            hotel           = hotel,
            rooms           = rooms,
            guests          = guests,
            reservations    = reservations,
            blocks          = roomBlocks,
            prefillRoom     = prefillRoom,
            prefillCheckIn  = prefillCheckIn,
            prefillCheckOut = prefillCheckOut,
            onDismiss = {
                showNewExternalDialog = false
                prefillRoom = null; prefillCheckIn = ""; prefillCheckOut = ""
            },
            onConfirm    = { req ->
                scope.launch {
                    try {
                        val response = client.post("$BASE_URL/api/reservations") {
                            contentType(ContentType.Application.Json)
                            setBody(req)
                        }
                        if (!response.status.isSuccess()) {
                            snackbar.showSnackbar(
                                if (response.status == HttpStatusCode.Conflict) {
                                    val detail = runCatching { response.bodyAsText() }.getOrNull()
                                    if (detail.isNullOrBlank()) s.conflictError else detail
                                } else s.serverError(response.status)
                            )
                            return@launch
                        }
                        showNewExternalDialog = false
                        prefillRoom = null; prefillCheckIn = ""; prefillCheckOut = ""
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                }
            },
            onCreateGuest = { req ->
                try {
                    val created: GuestDto = client.post("$BASE_URL/api/guests") {
                        contentType(ContentType.Application.Json)
                        setBody(req)
                    }.body()
                    guests = guests + created
                    created
                } catch (e: Exception) {
                    scope.launch { snackbar.showSnackbar(s.friendlyError(e)) }
                    null
                }
            }
        )
    }

    // ── Edit Reservation dialog ────────────────────────────────────────────────
    editReservation?.let { res ->
        ReservationEditDialog(
            existing   = res,
            rooms      = rooms,
            guests     = guests,
            reservations = reservations,
            blocks     = roomBlocks,
            priceRules = priceRules,
            client     = client,
            onDismiss  = { editReservation = null },
            onConfirm  = { req ->
                scope.launch {
                    try {
                        val response = client.put("$BASE_URL/api/reservations/${res.id}") {
                            contentType(ContentType.Application.Json)
                            setBody(req)
                        }
                        if (!response.status.isSuccess()) {
                            snackbar.showSnackbar(
                                if (response.status == HttpStatusCode.Conflict) {
                                    val detail = runCatching { response.bodyAsText() }.getOrNull()
                                    if (detail.isNullOrBlank()) s.conflictError else detail
                                } else s.serverError(response.status)
                            )
                            return@launch
                        }
                        editReservation = null
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                }
            },
            onDelete = {
                scope.launch {
                    try {
                        val response = client.delete("$BASE_URL/api/reservations/${res.id}")
                        if (!response.status.isSuccess()) {
                            snackbar.showSnackbar(s.serverError(response.status))
                            return@launch
                        }
                        reservations = reservations.filter { it.id != res.id }
                        editReservation = null
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                }
            },
            onCreateGuest = { req ->
                try {
                    val created: GuestDto = client.post("$BASE_URL/api/guests") {
                        contentType(ContentType.Application.Json)
                        setBody(req)
                    }.body()
                    guests = guests + created
                    created
                } catch (e: Exception) {
                    scope.launch { snackbar.showSnackbar(s.friendlyError(e)) }
                    null
                }
            },
            onAdjustmentsChanged = { scope.launch { loadData(showLoading = false) } }
        )
    }

    // ── Blocked (view-only) action dialog ───────────────────────────────────────
    if (showBlockedDialog) {
        AppAlertDialog(
            onDismissRequest = { showBlockedDialog = false },
            title = { Text(s.blockedActionTitle) },
            text  = { Text(s.blockedActionMsg) },
            confirmButton = {
                TextButton(onClick = { showBlockedDialog = false }) { Text(s.close) }
            }
        )
    }

    // ── Reservation detail dialog ──────────────────────────────────────────────
    optionRes?.let { res ->
        ReservationDetailDialog(
            res       = res,
            rooms     = rooms,
            guests    = guests,
            client    = client,
            readOnly  = readOnly,
            onBlocked = blockAction,
            onDismiss = { optionRes = null },
            onEdit    = { editReservation = res; optionRes = null },
            onPayments = { paymentsRes = res; optionRes = null },
            onEditGuest = { editGuestRes = res; optionRes = null },
            onInvoice  = onCreateInvoice?.let { cb -> { cb(res); optionRes = null } },
            onOpenInvoice = { inv -> onViewInvoice?.invoke(inv); optionRes = null },
            onSaveDescription = { desc ->
                scope.launch {
                    try {
                        client.put("$BASE_URL/api/reservations/${res.id}") {
                            contentType(ContentType.Application.Json)
                            setBody(UpdateReservationRequest(
                                roomId = res.roomId, guestId = res.guestId,
                                checkInDate = res.checkInDate, checkOutDate = res.checkOutDate,
                                status = res.status, adults = res.adults,
                                totalAmount = res.totalAmount, description = desc,
                                requiresDownPayment = res.requiresDownPayment,
                                downPaymentAmount   = res.downPaymentAmount
                            ))
                        }
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                }
            }
        )
    }

    // ── Manage Payments dialog ─────────────────────────────────────────────────
    paymentsRes?.let { res ->
        ManagePaymentsDialog(
            res               = res,
            client            = client,
            onDismiss         = { paymentsRes = null },
            onPaymentsChanged = { scope.launch { loadData(showLoading = false) } },
            onViewInvoice     = onViewInvoice?.let { cb -> { inv -> paymentsRes = null; cb(inv) } }
        )
    }

    // ── Block Room dialog ──────────────────────────────────────────────────────
    if (showBlockDialog) {
        BlockRoomDialog(
            rooms        = rooms,
            reservations = reservations,
            isSubmitting = blockSubmitting,
            onDismiss    = { showBlockDialog = false; blockSubmitting = false },
            onConfirm    = { requests ->
                scope.launch {
                    blockSubmitting = true
                    try {
                        requests.forEach { req ->
                            client.post("$BASE_URL/api/room-blocks") {
                                contentType(ContentType.Application.Json)
                                setBody(req)
                            }
                        }
                        showBlockDialog = false
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                    finally { blockSubmitting = false }
                }
            }
        )
    }

    // ── Block delete dialog ────────────────────────────────────────────────────
    editBlock?.let { block ->
        RoomBlockDeleteDialog(
            block     = block,
            onDismiss = { editBlock = null },
            onConfirm = {
                scope.launch {
                    try {
                        client.delete("$BASE_URL/api/room-blocks/${block.id}")
                        editBlock = null
                        loadData(showLoading = false)
                    } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                }
            }
        )
    }

    // ── Edit Guest dialog ──────────────────────────────────────────────────────
    editGuestRes?.let { res ->
        val guest = guests.find { it.id == res.guestId }
        if (guest != null) {
            EditGuestDialog(
                guest     = guest,
                onDismiss = { editGuestRes = null },
                onConfirm = { req ->
                    scope.launch {
                        try {
                            val updated: GuestDto = client.put("$BASE_URL/api/guests/${guest.id}") {
                                contentType(ContentType.Application.Json)
                                setBody(req)
                            }.body()
                            guests = guests.map { if (it.id == updated.id) updated else it }
                            editGuestRes = null
                            loadData(showLoading = false)
                        } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                    }
                }
            )
        }
    }
}

// ─── Month / year picker ──────────────────────────────────────────────────────

@Composable
private fun PeriodPicker(
    year: Int,
    month: Int,
    onMonthSelected: (Int) -> Unit,
    onYearSelected: (Int) -> Unit
) {
    val s = LocalStrings.current
    var monthOpen by remember { mutableStateOf(false) }
    var yearOpen  by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton(onClick = { monthOpen = true },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                Text("${monthName(month, s.locale)} ▾", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            }
            DropdownMenu(expanded = monthOpen, onDismissRequest = { monthOpen = false }) {
                (1..12).forEach { m ->
                    DropdownMenuItem(
                        text = { Text(monthName(m, s.locale),
                            fontWeight = if (m == month) FontWeight.Bold else FontWeight.Normal) },
                        onClick = { monthOpen = false; onMonthSelected(m) }
                    )
                }
            }
        }
        Box {
            TextButton(onClick = { yearOpen = true },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                Text("$year ▾", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            }
            DropdownMenu(expanded = yearOpen, onDismissRequest = { yearOpen = false }) {
                val thisYear = LocalDate.now().year
                (((thisYear - 5)..(thisYear + 5)).toSet() + year).sorted().forEach { y ->
                    DropdownMenuItem(
                        text = { Text("$y", fontWeight = if (y == year) FontWeight.Bold else FontWeight.Normal) },
                        onClick = { yearOpen = false; onYearSelected(y) }
                    )
                }
            }
        }
    }
}

// ─── Availability ("Dostępność") ──────────────────────────────────────────────

private sealed class DayOccupant {
    data class Res(val res: ReservationDto) : DayOccupant()
    data class Block(val block: RoomBlockDto) : DayOccupant()
}

private val AVAILABILITY_STATUSES = listOf("pending", "confirmed", "checked_in", "checked_out")

/** One small month calendar per room; each day is coloured by what occupies that night. */
@Composable
private fun RoomAvailabilityView(
    rooms: List<RoomDto>,
    reservations: List<ReservationDto>,
    blocks: List<RoomBlockDto>,
    year: Int,
    month: Int,
    onResClick: (ReservationDto) -> Unit,
    onBlockClick: (RoomBlockDto) -> Unit,
    onFreeDayClick: (RoomDto, LocalDate) -> Unit
) {
    val s = LocalStrings.current
    val weeks      = remember(year, month) { buildResWeeks(year, month) }
    val monthStart = LocalDate.of(year, month, 1)
    val monthEnd   = monthStart.with(TemporalAdjusters.lastDayOfMonth())

    // roomId → night → occupant. A night d is taken when checkIn <= d < checkOut (same for
    // blocks: toDate is exclusive). Cancelled / no-show stays don't hold the room.
    val occupancy: Map<Int, Map<LocalDate, DayOccupant>> = remember(reservations, blocks, year, month) {
        val byRoom = mutableMapOf<Int, MutableMap<LocalDate, DayOccupant>>()
        fun fill(roomId: Int, from: LocalDate, toExclusive: LocalDate, occ: DayOccupant) {
            var d = maxOf(from, monthStart)
            val last = minOf(toExclusive.minusDays(1), monthEnd)
            val map = byRoom.getOrPut(roomId) { mutableMapOf() }
            while (!d.isAfter(last)) { map.putIfAbsent(d, occ); d = d.plusDays(1) }
        }
        reservations.filter { it.status !in setOf("cancelled", "no_show") }.forEach { r ->
            val ci = runCatching { LocalDate.parse(r.checkInDate) }.getOrNull() ?: return@forEach
            val co = runCatching { LocalDate.parse(r.checkOutDate) }.getOrNull() ?: return@forEach
            fill(r.roomId, ci, co, DayOccupant.Res(r))
        }
        blocks.forEach { b ->
            val from = runCatching { LocalDate.parse(b.fromDate) }.getOrNull() ?: return@forEach
            val to   = runCatching { LocalDate.parse(b.toDate) }.getOrNull() ?: return@forEach
            fill(b.roomId, from, to, DayOccupant.Block(b))
        }
        byRoom
    }

    Column(Modifier.fillMaxSize()) {
        // Legend
        FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(s.availabilityLegendTitle, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterVertically))
            AvailabilityLegendChip(s.availabilityFree, Color.Transparent, MaterialTheme.colorScheme.onSurface, bordered = true)
            AVAILABILITY_STATUSES.forEach { st ->
                val (bg, fg) = STATUS_PALETTE.getValue(st)
                AvailabilityLegendChip(s.statusName(st), bg, fg)
            }
            AvailabilityLegendChip(s.blocked, BLOCK_COLOR, Color.White)
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            val gridState = rememberLazyGridState()
            LazyVerticalGrid(
                columns = GridCells.Adaptive(250.dp),
                state = gridState,
                contentPadding = PaddingValues(end = 12.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(rooms, key = { it.id }) { room ->
                    RoomAvailabilityCard(
                        room = room,
                        weeks = weeks,
                        nights = occupancy[room.id] ?: emptyMap(),
                        daysInMonth = monthEnd.dayOfMonth,
                        onResClick = onResClick,
                        onBlockClick = onBlockClick,
                        onFreeDayClick = { onFreeDayClick(room, it) }
                    )
                }
            }
            AppVerticalScrollbar(state = gridState, modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable
private fun AvailabilityLegendChip(label: String, bg: Color, fg: Color, bordered: Boolean = false) {
    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(bg)
            .then(if (bordered) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp))
                  else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = fg)
    }
}

@Composable
private fun RoomAvailabilityCard(
    room: RoomDto,
    weeks: List<List<RCalDay>>,
    nights: Map<LocalDate, DayOccupant>,
    daysInMonth: Int,
    onResClick: (ReservationDto) -> Unit,
    onBlockClick: (RoomBlockDto) -> Unit,
    onFreeDayClick: (LocalDate) -> Unit
) {
    val s = LocalStrings.current
    val today = LocalDate.now()
    val takenNights = nights.values.count { it is DayOccupant.Res }
    val outline = MaterialTheme.colorScheme.outlineVariant

    Surface(
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, outline),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${s.roomAbbr} ${room.number}", style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Text("$takenNights/$daysInMonth ${s.availabilityNightsTaken}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(room.typeName, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth()) {
                s.dowLabels.forEach { d ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text(d, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            weeks.forEach { week ->
                Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    week.forEach { cal ->
                        Box(Modifier.weight(1f).aspectRatio(1f)) {
                            if (cal.inMonth) {
                                AvailabilityDayCell(
                                    date = cal.date,
                                    occupant = nights[cal.date],
                                    isToday = cal.date == today,
                                    onResClick = onResClick,
                                    onBlockClick = onBlockClick,
                                    onFreeDayClick = onFreeDayClick
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AvailabilityDayCell(
    date: LocalDate,
    occupant: DayOccupant?,
    isToday: Boolean,
    onResClick: (ReservationDto) -> Unit,
    onBlockClick: (RoomBlockDto) -> Unit,
    onFreeDayClick: (LocalDate) -> Unit
) {
    val s = LocalStrings.current
    val (bg, fg) = when (occupant) {
        is DayOccupant.Res   -> STATUS_PALETTE[occupant.res.status] ?: (Color(0xFFE0E0E0) to Color(0xFF424242))
        is DayOccupant.Block -> BLOCK_COLOR to Color.White
        null                 -> Color.Transparent to MaterialTheme.colorScheme.onSurface
    }
    // First night of a stay/block gets a bar on its left edge, so back-to-back
    // stays with the same status stay distinguishable.
    val isStart = when (occupant) {
        is DayOccupant.Res   -> occupant.res.checkInDate == date.toString()
        is DayOccupant.Block -> occupant.block.fromDate == date.toString()
        null                 -> false
    }
    val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
    val shape = RoundedCornerShape(4.dp)
    val borderColor = when {
        isToday          -> MaterialTheme.colorScheme.primary
        occupant == null -> MaterialTheme.colorScheme.outlineVariant
        else             -> Color.Transparent
    }

    AppTooltipArea(
        tooltip = {
            val text = when (occupant) {
                is DayOccupant.Res   -> "${occupant.res.guestName} · ${s.statusName(occupant.res.status)}\n" +
                                        "${occupant.res.checkInDate} → ${occupant.res.checkOutDate}"
                is DayOccupant.Block -> "${occupant.block.reason?.takeIf { it.isNotBlank() } ?: s.blocked}\n" +
                                        "${occupant.block.fromDate} → ${occupant.block.toDate}"
                null                 -> null
            }
            if (text != null) {
                Surface(shape = RoundedCornerShape(4.dp), shadowElevation = 8.dp,
                    color = MaterialTheme.colorScheme.inverseSurface) {
                    Text(text, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
        }
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(shape)
                .background(bg)
                .border(if (isToday) 2.dp else 1.dp, borderColor, shape)
                .drawBehind {
                    if (isStart) drawRect(fg.copy(alpha = 0.6f), size = Size(3.dp.toPx(), size.height))
                }
                .clickable {
                    when (occupant) {
                        is DayOccupant.Res   -> onResClick(occupant.res)
                        is DayOccupant.Block -> onBlockClick(occupant.block)
                        null                 -> onFreeDayClick(date)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                color = if (occupant == null && isWeekend) MaterialTheme.colorScheme.error.copy(alpha = 0.75f) else fg
            )
        }
    }
}

// ─── Month grid ───────────────────────────────────────────────────────────────

@Composable
private fun ResMonthCalendar(
    year: Int,
    month: Int,
    reservations: List<ReservationDto>,
    holidays: List<HolidayDto> = emptyList(),
    settledChannelResIds: Set<Int> = emptySet(),
    onResClick: (ReservationDto) -> Unit
) {
    val s = LocalStrings.current
    val weeks = remember(year, month) { buildResWeeks(year, month) }
    val monthName = Month.of(month).getDisplayName(java.time.format.TextStyle.FULL, s.locale)

    Column(Modifier.fillMaxWidth()) {
        Text("$monthName $year", style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))

        Row(Modifier.fillMaxWidth()) {
            s.dowLabels.forEach { d ->
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(d, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(2.dp))

        weeks.forEach { week ->
            ResWeekRow(week, reservations, holidays, settledChannelResIds, onResClick)
        }
    }
}

// ─── Week row ─────────────────────────────────────────────────────────────────

@Composable
private fun ResWeekRow(
    week: List<RCalDay>,
    reservations: List<ReservationDto>,
    holidays: List<HolidayDto> = emptyList(),
    settledChannelResIds: Set<Int> = emptySet(),
    onResClick: (ReservationDto) -> Unit
) {
    val weekStart = week.first().date
    val weekEnd   = week.last().date
    val today     = LocalDate.now()
    val holidayMap: Map<LocalDate, HolidayDto> = remember(holidays, weekStart, weekEnd) {
        buildMap {
            holidays.forEach { h ->
                val from = maxOf(java.time.LocalDate.parse(h.fromDate), weekStart)
                val to   = minOf(java.time.LocalDate.parse(h.toDate), weekEnd)
                if (!from.isAfter(to)) {
                    var d = from
                    while (!d.isAfter(to)) {
                        putIfAbsent(d, h)
                        d = d.plusDays(1)
                    }
                }
            }
        }
    }

    // Reservations overlapping this week, sorted for consistent stacking
    val overlapping = reservations
        .filter {
            !LocalDate.parse(it.checkInDate).isAfter(weekEnd) &&
            !LocalDate.parse(it.checkOutDate).isBefore(weekStart)
        }
        .sortedWith(compareBy({ it.checkInDate }, { it.roomNumber }))

    val CELL_H   = 26.dp
    val BAND_H   = 15.dp
    val BAND_GAP = 2.dp
    val totalH   = CELL_H + (BAND_H + BAND_GAP) * overlapping.size + if (overlapping.isEmpty()) 0.dp else 3.dp

    BoxWithConstraints(Modifier.fillMaxWidth().height(totalH)) {
        val dayW = maxWidth / 7

        // Day number cells
        Row(Modifier.fillMaxWidth().height(CELL_H)) {
            week.forEach { cal ->
                val isToday = cal.date == today
                val isHoliday = cal.inMonth && cal.date in holidayMap
                Box(
                    Modifier.width(dayW).height(CELL_H)
                        .background(if (isHoliday) HOLIDAY_COLOR.copy(alpha = 0.50f) else Color.Transparent),
                    contentAlignment = Alignment.Center
                ) {
                    if (isToday) {
                        Box(Modifier.size(20.dp).clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary))
                    }
                    Text(
                        cal.date.dayOfMonth.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            isToday -> MaterialTheme.colorScheme.onPrimary
                            !cal.inMonth -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
                            cal.date.dayOfWeek == DayOfWeek.SATURDAY ||
                            cal.date.dayOfWeek == DayOfWeek.SUNDAY ->
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        // Reservation bands
        overlapping.forEachIndexed { idx, res ->
            val from      = LocalDate.parse(res.checkInDate)
            val to        = LocalDate.parse(res.checkOutDate)
            val clampFrom = if (from.isBefore(weekStart)) weekStart else from
            val clampTo   = if (to.isAfter(weekEnd))     weekEnd   else to

            val startOff = ChronoUnit.DAYS.between(weekStart, clampFrom).toInt()
            val endOff   = ChronoUnit.DAYS.between(weekStart, clampTo).toInt()

            val bLeft  = dayW * startOff + 1.dp
            val bWidth = dayW * (endOff - startOff + 1) - 2.dp
            val bTop   = CELL_H + (BAND_H + BAND_GAP) * idx

            val (bg, fg) = STATUS_PALETTE[res.status] ?: (Color(0xFFE0E0E0) to Color(0xFF424242))

            val showLabel = clampFrom == from || clampFrom == weekStart
            val s = LocalStrings.current
            val noteHead = res.description?.takeIf { it.isNotBlank() }?.replace("\n", "; ")
            val label = buildString {
                append("${s.roomAbbr} ${res.roomNumber} · ${res.guestName}")
                if (noteHead != null) append(" · $noteHead")
            }
            val dotColor = paymentDotColor(res.totalAmount, res.paidAmount, res.id in settledChannelResIds)
            val showDpBadge = dpPending(res) && clampFrom == from

            Box(
                Modifier
                    .offset(x = bLeft, y = bTop)
                    .width(bWidth)
                    .height(BAND_H)
                    .clip(RoundedCornerShape(
                        topStart    = if (clampFrom == from) 3.dp else 0.dp,
                        bottomStart = if (clampFrom == from) 3.dp else 0.dp,
                        topEnd      = if (clampTo   == to)   3.dp else 0.dp,
                        bottomEnd   = if (clampTo   == to)   3.dp else 0.dp
                    ))
                    .background(bg)
                    .clickable { onResClick(res) }
            ) {
                if (showDpBadge) {
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 2.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0xFFE65100))
                            .padding(horizontal = 2.dp, vertical = 1.dp)
                    ) {
                        Text("DP", style = MaterialTheme.typography.labelSmall.copy(fontSize = 7.sp),
                            color = Color.White)
                    }
                }
                if (showLabel) {
                    Text(
                        label,
                        modifier = Modifier.padding(start = if (showDpBadge) 18.dp else 4.dp,
                            end = if (dotColor != null) 12.dp else 4.dp)
                            .align(Alignment.CenterStart),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (dotColor != null && clampTo == to) {
                    Box(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 3.dp)
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                }
            }
        }
    }
}

// ─── Shared price helpers ─────────────────────────────────────────────────────

private data class PriceSegment(
    val fromDate: LocalDate,
    val toDate: LocalDate,   // exclusive (= checkout of this segment)
    val rule: PriceRuleDto?
) {
    val nights: Int get() = ChronoUnit.DAYS.between(fromDate, toDate).toInt()
}

private fun buildPriceSegments(
    priceRules: List<PriceRuleDto>,
    roomId: Int,
    checkIn: String,
    checkOut: String
): List<PriceSegment> {
    val cin  = runCatching { LocalDate.parse(checkIn.trim())  }.getOrNull() ?: return emptyList()
    val cout = runCatching { LocalDate.parse(checkOut.trim()) }.getOrNull() ?: return emptyList()
    if (!cout.isAfter(cin)) return emptyList()
    val totalNights = ChronoUnit.DAYS.between(cin, cout).toInt()
    val roomRules   = priceRules.filter { it.roomId == roomId }

    fun ruleForDay(day: LocalDate): PriceRuleDto? = roomRules
        .filter { r ->
            !LocalDate.parse(r.fromDate).isAfter(day) &&
            !LocalDate.parse(r.toDate).isBefore(day) &&
            totalNights >= r.minNights &&
            (r.maxNights == null || totalNights <= r.maxNights!!)
        }
        .maxByOrNull { it.minNights }

    val segments = mutableListOf<PriceSegment>()
    var segStart    = cin
    var currentRule = ruleForDay(cin)
    var day         = cin.plusDays(1)
    while (day.isBefore(cout)) {
        val rule = ruleForDay(day)
        if (rule?.id != currentRule?.id) {
            segments += PriceSegment(segStart, day, currentRule)
            segStart    = day
            currentRule = rule
        }
        day = day.plusDays(1)
    }
    segments += PriceSegment(segStart, cout, currentRule)
    return segments
}

// ─── Booking conflict helper ─────────────────────────────────────────────────

private fun conflictingReservations(
    reservations: List<ReservationDto>,
    roomId: Int,
    checkIn: String,
    checkOut: String,
    excludeId: Int? = null
): List<ReservationDto> {
    val cin  = runCatching { LocalDate.parse(checkIn.trim())  }.getOrNull() ?: return emptyList()
    val cout = runCatching { LocalDate.parse(checkOut.trim()) }.getOrNull() ?: return emptyList()
    if (!cout.isAfter(cin)) return emptyList()
    return reservations.filter { r ->
        r.roomId == roomId &&
        r.id != excludeId &&
        r.status !in listOf("cancelled", "no_show") &&
        LocalDate.parse(r.checkInDate).isBefore(cout) &&
        LocalDate.parse(r.checkOutDate).isAfter(cin)
    }
}

private fun hasReservationConflict(
    reservations: List<ReservationDto>,
    roomId: Int,
    checkIn: String,
    checkOut: String,
    excludeId: Int? = null
): Boolean = conflictingReservations(reservations, roomId, checkIn, checkOut, excludeId).isNotEmpty()

private fun conflictingBlocks(
    blocks: List<RoomBlockDto>,
    roomId: Int,
    checkIn: String,
    checkOut: String
): List<RoomBlockDto> {
    val cin  = runCatching { LocalDate.parse(checkIn.trim())  }.getOrNull() ?: return emptyList()
    val cout = runCatching { LocalDate.parse(checkOut.trim()) }.getOrNull() ?: return emptyList()
    if (!cout.isAfter(cin)) return emptyList()
    return blocks.filter { b ->
        b.roomId == roomId &&
        LocalDate.parse(b.fromDate).isBefore(cout) &&
        LocalDate.parse(b.toDate).isAfter(cin)
    }
}

private fun hasBlockConflict(
    blocks: List<RoomBlockDto>,
    roomId: Int,
    checkIn: String,
    checkOut: String
): Boolean = conflictingBlocks(blocks, roomId, checkIn, checkOut).isNotEmpty()

private fun formatReservationConflictDetails(items: List<ReservationDto>, locale: java.util.Locale): String {
    val fmt = java.time.format.DateTimeFormatter.ofPattern("d MMM", locale)
    return items.joinToString(", ") { r ->
        "${r.guestName} (${LocalDate.parse(r.checkInDate).format(fmt)} → ${LocalDate.parse(r.checkOutDate).format(fmt)})"
    }
}

private fun formatBlockConflictDetails(items: List<RoomBlockDto>, locale: java.util.Locale): String {
    val fmt = java.time.format.DateTimeFormatter.ofPattern("d MMM", locale)
    return items.joinToString(", ") { b ->
        val range = "${LocalDate.parse(b.fromDate).format(fmt)} → ${LocalDate.parse(b.toDate).format(fmt)}"
        if (b.reason.isNullOrBlank()) range else "$range (${b.reason})"
    }
}

@Composable
private fun ConflictWarningBox(
    roomNumber: String,
    conflictingRes: List<ReservationDto>,
    conflictingBlks: List<RoomBlockDto>
) {
    if (conflictingRes.isEmpty() && conflictingBlks.isEmpty()) return
    val s = LocalStrings.current
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (conflictingRes.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                Text("⚠", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                Text(
                    s.reservationConflictDetails(roomNumber, formatReservationConflictDetails(conflictingRes, s.locale)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
        if (conflictingBlks.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                Text("⚠", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                Text(
                    s.blockConflictDetails(roomNumber, formatBlockConflictDetails(conflictingBlks, s.locale)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

private fun formatAdults(a: Double): String =
    if (a % 1.0 == 0.0) a.toLong().toString() else "%.1f".format(a)

private fun dpPending(res: ReservationDto): Boolean {
    if (!res.requiresDownPayment) return false
    val required = res.downPaymentAmount ?: return true
    return res.paidAmount < required
}

private fun paymentDotColor(
    totalAmount: Double?,
    paidAmount: Double,
    channelSettled: Boolean = false
): Color? = when {
    // A channel reservation whose monthly payout has landed is paid in full, even though
    // no guest-side payment is recorded against it.
    channelSettled                          -> Color(0xFF4CAF50)
    totalAmount == null || totalAmount <= 0 -> null
    paidAmount >= totalAmount               -> Color(0xFF4CAF50)
    paidAmount > 0                          -> Color(0xFFFFC107)
    else                                    -> Color(0xFFF44336)
}

// ─── Detail dialog (shown when clicking a reservation) ───────────────────────

@Composable
private fun ReservationDetailDialog(
    res: ReservationDto,
    rooms: List<RoomDto>,
    guests: List<GuestDto>,
    client: HttpClient,
    readOnly: Boolean = false,
    onBlocked: () -> Unit = {},
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onPayments: () -> Unit,
    onEditGuest: () -> Unit,
    onInvoice: (() -> Unit)? = null,
    onOpenInvoice: ((InvoiceDto) -> Unit)? = null,
    onSaveDescription: (String?) -> Unit
) {
    val nights = remember(res.checkInDate, res.checkOutDate) {
        runCatching { ChronoUnit.DAYS.between(LocalDate.parse(res.checkInDate), LocalDate.parse(res.checkOutDate)).toInt() }.getOrDefault(0)
    }
    val room  = rooms.find { it.id == res.roomId }
    val guest = guests.find { it.id == res.guestId }
    var description       by remember(res.id) { mutableStateOf(res.description ?: "") }
    var editingNote       by remember(res.id) { mutableStateOf(false) }
    var reservationInvoice by remember(res.id) { mutableStateOf<InvoiceDto?>(null) }
    var channelPayouts    by remember(res.id) { mutableStateOf<List<ChannelPayoutDto>>(emptyList()) }
    var payoutOverrides   by remember(res.id) { mutableStateOf(PayoutOverrides.EMPTY) }
    val s = LocalStrings.current

    LaunchedEffect(res.id) {
        try {
            val invoices = client.get("$BASE_URL/api/invoices?hotelId=${res.hotelId}").body<List<InvoiceDto>>()
            reservationInvoice = invoices.firstOrNull { it.reservationId == res.id }
        } catch (_: Exception) {}
        if (PayoutAttribution.isChannelReservation(res)) {
            try {
                channelPayouts = client.get("$BASE_URL/api/channel-payouts?hotelId=${res.hotelId}").body()
                payoutOverrides = PayoutOverrides.from(
                    client.get("$BASE_URL/api/channel-payout-overrides?hotelId=${res.hotelId}").body()
                )
            } catch (_: Exception) {}
        }
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.reservationDetailTitle(res.id)) },
        text = {
            val detailScrollState = rememberScrollState()
            Box {
            Column(
                Modifier.fillMaxWidth().verticalScroll(detailScrollState).padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Guest header
                Text(res.guestName, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold)
                guest?.let { g ->
                    val phone = formatPhone(g.countryCode, g.phoneNumber)
                    val contact = listOfNotNull(phone, g.nationality).joinToString(" · ")
                    if (contact.isNotBlank())
                        Text(contact, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (g.blacklisted) {
                        Text(
                            s.blacklistedWarning,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 2.dp))

                // Dates — shown prominently
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column {
                        Text(s.checkIn, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(res.checkInDate, style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold)
                    }
                    Column {
                        Text(s.checkOut, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(res.checkOutDate, style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold)
                    }
                    Column {
                        Text(s.nightsLabel, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(nights.toString(), style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold)
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 2.dp))

                SummaryRow(s.roomDetailLabel, room?.let { "${s.roomLabel(it.number)} · ${it.typeName}" } ?: s.roomLabel(res.roomNumber))
                SummaryRow(s.adultsLabel, formatAdults(res.adults))
                SummaryRow(s.statusLabel, s.statusName(res.status))
                if (dpPending(res)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(s.downPmtLabel, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(72.dp))
                        Text(
                            res.downPaymentAmount?.let { "${"%.2f".format(it)} ${s.plnRequired}" } ?: s.plnRequired,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFE65100)
                        )
                    }
                }
                res.totalAmount?.let { total ->
                    SummaryRow(s.totalLabel, "${"%.2f".format(total)} PLN")
                    if (PayoutAttribution.isChannelReservation(res)) {
                        // The guest settled with Booking, not the desk — a guest-side
                        // "remaining" balance here is meaningless. The real status is the
                        // monthly payout, shown in its own section below.
                        Text(
                            s.channelPaidToBooking,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        SummaryRow(s.paidLabel,  "${"%.2f".format(res.paidAmount)} PLN")
                        val remaining = total - res.paidAmount
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(s.remainingLabel, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(72.dp))
                            Text(
                                "${"%.2f".format(remaining)} PLN",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (remaining <= 0) Color(0xFF4CAF50) else Color(0xFFF44336)
                            )
                        }
                    }
                }

                // Channel reservations are settled by a monthly payout, not by the guest paying
                // us directly — the payments above are what Booking said the guest was charged.
                if (PayoutAttribution.isChannelReservation(res)) {
                    // Respects a manual override, so this agrees with the payouts page rather
                    // than showing the derived month the override was created to correct.
                    val payoutMonth = remember(res.checkOutDate, payoutOverrides) {
                        runCatching { payoutOverrides.effectiveMonth(res) }.getOrNull()
                    }
                    val isExcluded = payoutOverrides.isExcluded(res)
                    if (isExcluded) {
                        HorizontalDivider(Modifier.padding(vertical = 2.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(s.payoutSettledByMonth, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(72.dp))
                            Text(
                                s.payoutExcludedSection,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        payoutOverrides.forReservation(res)?.reason?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
                        }
                    } else if (payoutMonth != null) {
                        val payout = channelPayouts.firstOrNull {
                            it.year == payoutMonth.year && it.month == payoutMonth.monthValue
                        }
                        val monthLabel = s.monthYearLabel(payoutMonth.monthValue, payoutMonth.year)
                        HorizontalDivider(Modifier.padding(vertical = 2.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(s.payoutSettledByMonth, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(72.dp))
                            Text(
                                monthLabel,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                if (payout != null) "· ${s.payoutSettled}" else "· ${s.payoutNotSettled}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (payout != null) Color(0xFF4CAF50)
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // The derived Thursday date only explains the month when the month is
                        // actually derived — showing it for a manual override would contradict
                        // the month above it.
                        Text(
                            if (payoutOverrides.isOverridden(res)) s.payoutOverridden
                            else s.payoutPaidOn(
                                PayoutAttribution.payoutDate(LocalDate.parse(res.checkOutDate)).toString()
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                    }
                }

                reservationInvoice?.let { inv ->
                    HorizontalDivider(Modifier.padding(vertical = 2.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(s.invoiceLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(72.dp))
                        Text(
                            inv.invoiceNumber,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { onOpenInvoice?.invoke(inv) }
                        )
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 2.dp))

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(s.notesLabel, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!editingNote) {
                        TextButton(
                            onClick = { if (readOnly) onBlocked() else editingNote = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text(s.editNoteBtn, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (editingNote) {
                    val editScrollState = rememberScrollState()
                    val noteFieldState = rememberTextFieldState(description)
                    LaunchedEffect(noteFieldState.text) { description = noteFieldState.text.toString() }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 72.dp, max = 160.dp)
                            .border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outline,
                                shape = MaterialTheme.shapes.extraSmall
                            )
                    ) {
                        BasicTextField(
                            state = noteFieldState,
                            scrollState = editScrollState,
                            lineLimits = TextFieldLineLimits.MultiLine(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                // AltGr+letter (e.g. Polish "ż" = AltGr+Z) is reported by AWT/Skiko on Windows
                                // as Ctrl+Alt+<letter>, which the built-in TextFieldState shortcut handling
                                // matches as Ctrl+Z (undo) and wipes the whole note. Swallow undo/redo
                                // shortcuts here before they reach that handler; the character itself still
                                // comes through via the separate key-typed path, unaffected by this.
                                .onPreviewKeyEvent { event ->
                                    event.type == KeyEventType.KeyDown &&
                                        event.isCtrlPressed &&
                                        (event.key == Key.Z || event.key == Key.Y)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .padding(end = 8.dp),
                            decorator = { innerTextField ->
                                if (noteFieldState.text.isEmpty()) {
                                    Text(
                                        s.notesPlaceholder,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                    )
                                }
                                innerTextField()
                            }
                        )
                        AppVerticalScrollbar(
                            state    = editScrollState,
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        )
                    }
                } else {
                    val scrollState = rememberScrollState()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 40.dp, max = 160.dp)
                            .border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                                shape = MaterialTheme.shapes.extraSmall
                            )
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .padding(end = 8.dp)
                                .verticalScroll(scrollState)
                        ) {
                            if (description.isBlank()) {
                                Text(
                                    s.notesPlaceholder,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                )
                            } else {
                                Text(description, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        AppVerticalScrollbar(
                            state    = scrollState,
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        )
                    }
                }
            }
            AppVerticalScrollbar(
                state    = detailScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (editingNote) {
                    Button(
                        onClick = {
                            onSaveDescription(description.trim().ifBlank { null })
                            editingNote = false
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(s.saveNotesBtn) }
                }
                OutlinedButton(onClick = { if (readOnly) onBlocked() else onEdit() }, modifier = Modifier.fillMaxWidth()) { Text(s.editReservationBtn) }
                OutlinedButton(onClick = { if (readOnly) onBlocked() else onPayments() }, modifier = Modifier.fillMaxWidth()) { Text(s.managePaymentsBtn) }
                OutlinedButton(onClick = { if (readOnly) onBlocked() else onEditGuest() }, modifier = Modifier.fillMaxWidth()) { Text(s.editGuestBtn) }
                onInvoice?.let { createAction ->
                    val inv = reservationInvoice
                    if (inv == null) {
                        OutlinedButton(
                            onClick  = { if (readOnly) onBlocked() else createAction() },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(s.createInvoiceBtn) }
                    }
                    if (inv != null) {
                        OutlinedButton(
                            onClick  = { onOpenInvoice?.invoke(inv) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(s.viewInvoiceBtn) }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(s.close) }
            }
        }
    )
}

// ─── Manage Payments dialog ───────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManagePaymentsDialog(
    res: ReservationDto,
    client: HttpClient,
    onDismiss: () -> Unit,
    onPaymentsChanged: () -> Unit = {},
    onViewInvoice: ((InvoiceDto) -> Unit)? = null
) {
    val scope    = rememberCoroutineScope()
    val s        = LocalStrings.current
    val snackbar = LocalSnackbar.current
    var payments          by remember { mutableStateOf<List<PaymentDto>>(emptyList()) }
    var reservationInvoice by remember { mutableStateOf<InvoiceDto?>(null) }
    var loading  by remember { mutableStateOf(true) }

    // Add-payment form state
    var isDeposit             by remember { mutableStateOf(false) }
    var amountInput           by remember { mutableStateOf("") }
    var paidAtInput           by remember { mutableStateOf(LocalDate.now().toString()) }
    var notesInput            by remember { mutableStateOf("") }
    var receiptType           by remember { mutableStateOf("") }
    var receiptNumberInput    by remember { mutableStateOf("") }
    var useCustomInvoiceNumber by remember { mutableStateOf(false) }
    var showDatePicker        by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        try {
            payments = client.get("$BASE_URL/api/reservations/${res.id}/payments").body()
            val invoices = client.get("$BASE_URL/api/invoices?hotelId=${res.hotelId}").body<List<InvoiceDto>>()
            reservationInvoice = invoices.firstOrNull { it.reservationId == res.id }
        }
        catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
        loading = false
    }

    LaunchedEffect(res.id) { reload() }

    LaunchedEffect(reservationInvoice) {
        if (reservationInvoice != null && receiptType.isBlank()) {
            receiptType = "invoice"
        }
    }

    val totalPaid = remember(payments) { payments.sumOf { it.amount } }
    val remaining = res.totalAmount?.let { it - totalPaid }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.paymentsTitle(res.id)) },
        text = {
            val paymentsScrollState = rememberScrollState()
            Box {
            Column(
                Modifier.fillMaxWidth().verticalScroll(paymentsScrollState).padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Summary row
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    res.totalAmount?.let {
                        Column {
                            Text(s.totalLabel, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${"%.2f".format(it)} PLN", style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Column {
                        Text(s.paidLabel, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${"%.2f".format(totalPaid)} PLN", style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    remaining?.let {
                        Column {
                            Text(s.remainingLabel, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${"%.2f".format(it)} PLN", style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (it > 0) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                if (res.requiresDownPayment && res.downPaymentAmount != null) {
                    val dpCovered = totalPaid >= res.downPaymentAmount!!
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (dpCovered) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.errorContainer
                            )
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (dpCovered) "✓" else "⚠",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (dpCovered) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            s.downPaymentNeeded("%.2f".format(res.downPaymentAmount)),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (dpCovered) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }

                HorizontalDivider()

                // Payments table
                if (loading) {
                    CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                } else if (payments.isEmpty()) {
                    Text(s.noPayments,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    var expandedId by remember { mutableStateOf<Int?>(null) }
                    // Header
                    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 8.dp, vertical = 4.dp)) {
                        Text(s.typeCol,   style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.3f))
                        Text(s.amountCol, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.2f))
                        Text(s.dateCol,   style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.1f))
                        Text(s.docCol,    style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.5f))
                        Spacer(Modifier.width(28.dp))
                    }
                    payments.forEach { p ->
                        val expanded = expandedId == p.id
                        val docLabel = s.docLabel(p.receiptType, p.receiptNumber)
                        Column(
                            Modifier.fillMaxWidth()
                                .clickable { expandedId = if (expanded) null else p.id }
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (p.isDeposit) s.downPaymentName else s.paymentName,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1.3f)
                                )
                                Text("${"%.2f".format(p.amount)} ${p.currency ?: "PLN"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1.2f))
                                Text(p.paidAt ?: "—",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1.1f),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val inv = reservationInvoice
                                val isAppInvoiceLink = p.receiptType == "invoice" && inv != null && onViewInvoice != null
                                Text(docLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1.5f).then(
                                        if (isAppInvoiceLink) Modifier.clickable { onViewInvoice!!(inv!!) } else Modifier
                                    ),
                                    color = if (p.receiptType != null) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                client.delete("$BASE_URL/api/payments/${p.id}")
                                                reload()
                                                // Server reverts to pending if down payment coverage drops below the required amount.
                                                onPaymentsChanged()
                                            } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                                        }
                                    },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Text("✕", style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error)
                                }
                            }
                            if (expanded) {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    SummaryRow(s.typeRow,   if (p.isDeposit) s.downPaymentName else s.paymentName)
                                    SummaryRow(s.amountRow, "${"%.2f".format(p.amount)} ${p.currency ?: "PLN"}")
                                    SummaryRow(s.dateRow,   p.paidAt ?: "—")
                                    if (!p.notes.isNullOrBlank()) SummaryRow(s.notesLabel, p.notes!!)
                                    val rType = p.receiptType
                                    if (rType != null) {
                                        SummaryRow(s.docTypeRow, rType.replaceFirstChar { it.uppercaseChar() })
                                        val appInv = reservationInvoice
                                        if (rType == "invoice" && appInv != null && onViewInvoice != null) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Text(s.docNumberRow, style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.width(72.dp))
                                                Text(appInv.invoiceNumber,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.clickable { onViewInvoice(appInv) })
                                            }
                                        } else {
                                            SummaryRow(s.docNumberRow, p.receiptNumber ?: "—")
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp)
                    }
                }


                HorizontalDivider()
                Text(s.addPaymentSection, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold)

                // Type toggle
                Row(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    listOf(false to s.paymentName, true to s.downPaymentName).forEach { (deposit, label) ->
                        val sel = isDeposit == deposit
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                                .clickable { isDeposit = deposit }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium,
                                color = if (sel) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = amountInput,
                        onValueChange = { amountInput = it },
                        label = { Text(s.amountFieldLabel) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = paidAtInput,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(s.dateFieldLabel) },
                        trailingIcon = {
                            TextButton(onClick = { showDatePicker = true },
                                contentPadding = PaddingValues(horizontal = 8.dp)) {
                                Text(s.pick, style = MaterialTheme.typography.labelSmall)
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (showDatePicker) {
                    val initDate = remember(paidAtInput) {
                        runCatching { LocalDate.parse(paidAtInput) }.getOrElse { LocalDate.now() }
                    }
                    AppSingleDatePickerDialog(
                        initialDate = initDate,
                        onDismiss = { showDatePicker = false },
                        onConfirm = { date ->
                            paidAtInput = date.toString()
                            showDatePicker = false
                        }
                    )
                }
                OutlinedTextField(
                    value = notesInput,
                    onValueChange = { notesInput = it },
                    label = { Text(s.notesLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Receipt/invoice type toggle
                Row(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    listOf("" to s.nothing, "receipt" to s.receiptLabel, "invoice" to s.invoiceLabel).forEach { (value, label) ->
                        val sel = receiptType == value
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (sel) MaterialTheme.colorScheme.secondary else Color.Transparent)
                                .clickable { receiptType = value; receiptNumberInput = ""; useCustomInvoiceNumber = false }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium,
                                color = if (sel) MaterialTheme.colorScheme.onSecondary
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (receiptType == "receipt") {
                    OutlinedTextField(
                        value = receiptNumberInput,
                        onValueChange = { receiptNumberInput = it },
                        label = { Text(s.receiptNumberLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else if (receiptType == "invoice") {
                    Row(
                        Modifier.fillMaxWidth().clickable { useCustomInvoiceNumber = !useCustomInvoiceNumber },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = useCustomInvoiceNumber, onCheckedChange = { useCustomInvoiceNumber = it })
                        Text(s.customInvoiceNumberLabel, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (useCustomInvoiceNumber) {
                        OutlinedTextField(
                            value = receiptNumberInput,
                            onValueChange = { receiptNumberInput = it },
                            label = { Text(s.invoiceNumberLabel) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        val appInv = reservationInvoice
                        if (appInv != null) {
                            LaunchedEffect(appInv.invoiceNumber) { receiptNumberInput = appInv.invoiceNumber }
                            Surface(
                                shape    = RoundedCornerShape(6.dp),
                                color    = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment     = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(s.invoiceNumberLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer)
                                        Text(appInv.invoiceNumber,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer)
                                    }
                                    if (onViewInvoice != null) {
                                        TextButton(onClick = { onViewInvoice(appInv) }) {
                                            Text(s.viewInvoiceBtn)
                                        }
                                    }
                                }
                            }
                        } else {
                            LaunchedEffect(Unit) { receiptNumberInput = "" }
                            Surface(
                                shape    = RoundedCornerShape(6.dp),
                                color    = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    s.noInvoiceForReservation,
                                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                val canAdd = (amountInput.toAmountOrNull() ?: -1.0) > 0
                Button(
                    onClick = {
                        scope.launch {
                            try {
                                client.post("$BASE_URL/api/reservations/${res.id}/payments") {
                                    contentType(ContentType.Application.Json)
                                    setBody(CreatePaymentRequest(
                                        isDeposit     = isDeposit,
                                        amount        = amountInput.toAmountOrNull() ?: 0.0,
                                        paidAt        = paidAtInput.trim().ifBlank { null },
                                        notes         = notesInput.trim().ifBlank { null },
                                        receiptType   = receiptType.ifBlank { null },
                                        receiptNumber = receiptNumberInput.trim().ifBlank { null }
                                    ))
                                }
                                amountInput        = ""
                                paidAtInput        = LocalDate.now().toString()
                                notesInput         = ""
                                isDeposit          = false
                                receiptType        = ""
                                receiptNumberInput = ""
                                reload()
                                // Server auto-confirms a pending down-payment reservation once paid covers it.
                                onPaymentsChanged()
                            } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                        }
                    },
                    enabled = canAdd,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(s.addPaymentBtn) }
            }
            AppVerticalScrollbar(
                state    = paymentsScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.close) } }
    )
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}

// ─── New Reservation dialog ───────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewReservationDialog(
    hotel: UserHotelRoleDto,
    rooms: List<RoomDto>,
    guests: List<GuestDto>,
    reservations: List<ReservationDto>,
    blocks: List<RoomBlockDto>,
    priceRules: List<PriceRuleDto>,
    prefillRoom: RoomDto? = null,
    prefillCheckIn: String = "",
    prefillCheckOut: String = "",
    onDismiss: () -> Unit,
    onConfirm: (CreateReservationRequest, List<CreatePriceAdjustmentRequest>) -> Unit,
    onCreateGuest: suspend (CreateGuestRequest) -> GuestDto?
) {
    var selectedRoom    by remember { mutableStateOf(prefillRoom ?: rooms.firstOrNull()) }
    var roomExpanded    by remember { mutableStateOf(false) }
    var checkIn   by remember { mutableStateOf(prefillCheckIn) }
    var checkOut  by remember { mutableStateOf(prefillCheckOut) }
    var adults    by remember { mutableStateOf(selectedRoom?.maxGuests?.toString() ?: "1") }
    var requiresDownPayment    by remember { mutableStateOf(false) }
    var downPaymentAmountInput by remember { mutableStateOf("") }
    var guestFirstName   by remember { mutableStateOf("") }
    var guestLastName    by remember { mutableStateOf("") }
    var guestCountryCode by remember { mutableStateOf("") }
    var guestPhoneNumber by remember { mutableStateOf("") }
    var selectedGuest    by remember { mutableStateOf<GuestDto?>(null) }
    var pendingAdjustments by remember { mutableStateOf<List<CreatePriceAdjustmentRequest>>(emptyList()) }
    var adjAmountInput   by remember { mutableStateOf("") }
    var adjDescInput     by remember { mutableStateOf("") }
    var noteInput        by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val s = LocalStrings.current
    var guestCountry by remember { mutableStateOf(s.defaultCountryName) }

    LaunchedEffect(selectedRoom?.id) {
        selectedRoom?.let { adults = it.maxGuests.toString() }
    }
    val segments = remember(selectedRoom?.id, checkIn, checkOut, priceRules) {
        buildPriceSegments(priceRules, selectedRoom?.id ?: -1, checkIn, checkOut)
    }
    var segmentPpns by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(segments) {
        segmentPpns = segments.map { it.rule?.pricePerPersonPerNight?.let { p -> "%.2f".format(p) } ?: "" }
    }
    val totalGuests = adults.toDoubleOrNull() ?: 1.0
    val computedTotal = segments.indices
        .mapNotNull { i -> segmentPpns.getOrNull(i)?.toAmountOrNull()?.let { it * segments[i].nights * totalGuests } }
        .takeIf { it.size == segments.size && segments.isNotEmpty() }
        ?.sum()
    val adjustmentsSum = pendingAdjustments.sumOf { it.amount }
    val guestReady = selectedGuest != null || guestLastName.isNotBlank()
    val conflictingRes = remember(selectedRoom?.id, checkIn, checkOut, reservations) {
        if (selectedRoom == null || checkIn.isBlank() || checkOut.isBlank()) emptyList()
        else conflictingReservations(reservations, selectedRoom!!.id, checkIn, checkOut)
    }
    val conflictingBlks = remember(selectedRoom?.id, checkIn, checkOut, blocks) {
        if (selectedRoom == null || checkIn.isBlank() || checkOut.isBlank()) emptyList()
        else conflictingBlocks(blocks, selectedRoom!!.id, checkIn, checkOut)
    }
    val conflict = conflictingRes.isNotEmpty() || conflictingBlks.isNotEmpty()
    val valid = selectedRoom != null && guestReady &&
        checkIn.isNotBlank() && checkOut.isNotBlank() && adults.toDoubleOrNull() != null && !conflict

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.newReservationTitle) },
        text = {
            val newResScrollState = rememberScrollState()
            Box {
            Column(Modifier.fillMaxWidth().verticalScroll(newResScrollState).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ExposedDropdownMenuBox(expanded = roomExpanded, onExpandedChange = { roomExpanded = it }) {
                    OutlinedTextField(
                        value = selectedRoom?.let { "${s.roomLabel(it.number)} · ${it.typeName}" } ?: s.selectRoomHint,
                        onValueChange = {}, readOnly = true, label = { Text(s.roomFieldLabel) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(roomExpanded) },
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(), singleLine = true
                    )
                    ExposedDropdownMenu(expanded = roomExpanded, onDismissRequest = { roomExpanded = false }) {
                        rooms.forEach { room ->
                            DropdownMenuItem(
                                text = { Text("${s.roomLabel(room.number)} · ${room.typeName} (max ${room.maxGuests})") },
                                onClick = { selectedRoom = room; roomExpanded = false }
                            )
                        }
                    }
                }
                GuestInputSection(
                    guests = guests,
                    selectedGuest = selectedGuest,
                    onSelectedGuestChange = { selectedGuest = it },
                    firstName = guestFirstName,
                    onFirstNameChange = { guestFirstName = it; selectedGuest = null },
                    lastName = guestLastName,
                    onLastNameChange = { guestLastName = it; selectedGuest = null },
                    countryCode = guestCountryCode,
                    onCountryCodeChange = { guestCountryCode = it },
                    phoneNumber = guestPhoneNumber,
                    onPhoneNumberChange = { guestPhoneNumber = it },
                    country = guestCountry,
                    onCountryChange = { guestCountry = it },
                    countryOptions = s.countryNames
                )
                HorizontalDivider()
                ResDateRangePickerFields(
                    checkInLabel = s.checkInLabel, checkIn = checkIn, onCheckInChange = { checkIn = it },
                    checkOutLabel = s.checkOutLabel, checkOut = checkOut, onCheckOutChange = { checkOut = it }
                )
                ConflictWarningBox(selectedRoom?.number ?: "", conflictingRes, conflictingBlks)
                OutlinedTextField(adults, { adults = it }, label = { Text(s.adultsLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                HorizontalDivider()
                PriceBreakdownSection(
                    segments     = segments,
                    segmentPpns  = segmentPpns,
                    onPpnChange  = { i, v -> segmentPpns = segmentPpns.toMutableList().also { it[i] = v } },
                    totalGuests  = totalGuests
                )
                // ── Price Adjustments ─────────────────────────────────────────
                HorizontalDivider()
                Text(s.priceAdjustmentsTitle, style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (pendingAdjustments.isEmpty()) {
                            Text(s.noAdjustments, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            pendingAdjustments.forEachIndexed { idx, adj ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("%.2f PLN".format(adj.amount),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (adj.amount < 0) MaterialTheme.colorScheme.error
                                                    else MaterialTheme.colorScheme.primary)
                                        if (!adj.description.isNullOrBlank()) {
                                            Text(
                                                adj.description!!, style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    IconButton(
                                        onClick = { pendingAdjustments = pendingAdjustments.toMutableList().also { it.removeAt(idx) } },
                                        modifier = Modifier.size(28.dp)
                                    ) { Text("×", style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                }
                            }
                        }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = adjAmountInput, onValueChange = { adjAmountInput = it },
                                label = { Text(s.adjustmentAmountLabel, style = MaterialTheme.typography.labelSmall) },
                                singleLine = true, modifier = Modifier.widthIn(min = 90.dp, max = 130.dp)
                            )
                            OutlinedTextField(
                                value = adjDescInput, onValueChange = { adjDescInput = it },
                                label = { Text(s.adjustmentDescriptionLabel, style = MaterialTheme.typography.labelSmall) },
                                singleLine = true, modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    val amount = adjAmountInput.toAmountOrNull() ?: return@Button
                                    pendingAdjustments = pendingAdjustments + CreatePriceAdjustmentRequest(
                                        amount = amount,
                                        description = adjDescInput.trim().ifBlank { null }
                                    )
                                    adjAmountInput = ""; adjDescInput = ""
                                },
                                enabled = adjAmountInput.toAmountOrNull() != null
                            ) { Text(s.add) }
                        }
                        if (pendingAdjustments.isNotEmpty() && computedTotal != null) {
                            HorizontalDivider(thickness = 0.5.dp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(s.segmentsBaseTotal, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("${"%.2f".format(computedTotal)} PLN", style = MaterialTheme.typography.labelSmall)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(s.adjustmentsTotal, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("%+.2f PLN".format(adjustmentsSum), style = MaterialTheme.typography.labelSmall,
                                    color = if (adjustmentsSum < 0) MaterialTheme.colorScheme.error
                                            else MaterialTheme.colorScheme.primary)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(s.effectiveTotalLabel, style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold)
                                Text("${"%.2f".format(computedTotal + adjustmentsSum)} PLN",
                                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                HorizontalDivider()
                OutlinedTextField(
                    value = noteInput,
                    onValueChange = { noteInput = it },
                    label = { Text(s.notesLabel) },
                    placeholder = { Text(s.notesPlaceholder) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().clickable { requiresDownPayment = !requiresDownPayment },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(checked = requiresDownPayment, onCheckedChange = { requiresDownPayment = it })
                    Text(s.requiresDownPayment, style = MaterialTheme.typography.bodyMedium)
                }
                if (requiresDownPayment) {
                    OutlinedTextField(
                        value = downPaymentAmountInput,
                        onValueChange = { downPaymentAmountInput = it },
                        label = { Text(s.downPaymentAmountLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            AppVerticalScrollbar(
                state    = newResScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        val guestId = selectedGuest?.id ?: run {
                            onCreateGuest(CreateGuestRequest(
                                firstName   = guestFirstName.trim().ifBlank { null },
                                lastName    = guestLastName.trim(),
                                countryCode = guestCountryCode.trim().ifBlank { null },
                                phoneNumber = guestPhoneNumber.trim().ifBlank { null },
                                nationality = guestCountry.trim().ifBlank { null }
                            ))?.id
                        } ?: return@launch
                        val builtSegments = if (segments.size == segmentPpns.size && segments.isNotEmpty()) {
                            segments.indices.mapNotNull { i ->
                                val ppn = segmentPpns.getOrNull(i)?.toAmountOrNull() ?: return@mapNotNull null
                                CreatePriceSegmentRequest(
                                    fromDate               = segments[i].fromDate.toString(),
                                    toDate                 = segments[i].toDate.toString(),
                                    pricePerPersonPerNight = ppn,
                                    adults                 = totalGuests,
                                    currency               = "PLN",
                                    priceRuleId            = segments[i].rule?.id
                                )
                            }.takeIf { it.size == segments.size }
                        } else null
                        onConfirm(
                            CreateReservationRequest(
                                hotelId = hotel.hotelId, roomId = selectedRoom!!.id, guestId = guestId,
                                checkInDate = checkIn.trim(), checkOutDate = checkOut.trim(),
                                status = if (requiresDownPayment) "pending" else "confirmed",
                                adults = adults.trim().toDoubleOrNull() ?: 1.0,
                                totalAmount = computedTotal?.let { it + adjustmentsSum } ?: computedTotal,
                                description = noteInput.trim().ifBlank { null },
                                requiresDownPayment = requiresDownPayment,
                                downPaymentAmount   = if (requiresDownPayment) downPaymentAmountInput.toAmountOrNull() else null,
                                priceSegments       = builtSegments ?: emptyList()
                            ),
                            pendingAdjustments
                        )
                    }
                }, enabled = valid
            ) { Text(s.create) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } }
    )
}

// ─── New External Reservation dialog ─────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewExternalReservationDialog(
    hotel: UserHotelRoleDto,
    rooms: List<RoomDto>,
    guests: List<GuestDto>,
    reservations: List<ReservationDto>,
    blocks: List<RoomBlockDto>,
    prefillRoom: RoomDto? = null,
    prefillCheckIn: String = "",
    prefillCheckOut: String = "",
    onDismiss: () -> Unit,
    onConfirm: (CreateReservationRequest) -> Unit,
    onCreateGuest: suspend (CreateGuestRequest) -> GuestDto?
) {
    var selectedRoom     by remember { mutableStateOf(prefillRoom ?: rooms.firstOrNull()) }
    var roomExpanded     by remember { mutableStateOf(false) }
    var statusExpanded   by remember { mutableStateOf(false) }
    var checkIn          by remember { mutableStateOf(prefillCheckIn) }
    var checkOut         by remember { mutableStateOf(prefillCheckOut) }
    var adults           by remember { mutableStateOf(selectedRoom?.maxGuests?.toString() ?: "1") }
    var status           by remember { mutableStateOf("confirmed") }
    var totalAmountInput by remember { mutableStateOf("") }
    var externalRefInput by remember { mutableStateOf("") }
    var guestFirstName   by remember { mutableStateOf("") }
    var guestLastName    by remember { mutableStateOf("") }
    var guestCountryCode by remember { mutableStateOf("") }
    var guestPhoneNumber by remember { mutableStateOf("") }
    var selectedGuest    by remember { mutableStateOf<GuestDto?>(null) }
    var noteInput         by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val s = LocalStrings.current
    var guestCountry by remember { mutableStateOf(s.defaultCountryName) }

    LaunchedEffect(selectedRoom?.id) {
        selectedRoom?.let { adults = it.maxGuests.toString() }
    }

    val conflictingRes = remember(selectedRoom?.id, checkIn, checkOut, reservations) {
        if (selectedRoom == null || checkIn.isBlank() || checkOut.isBlank()) emptyList()
        else conflictingReservations(reservations, selectedRoom!!.id, checkIn, checkOut)
    }
    val conflictingBlks = remember(selectedRoom?.id, checkIn, checkOut, blocks) {
        if (selectedRoom == null || checkIn.isBlank() || checkOut.isBlank()) emptyList()
        else conflictingBlocks(blocks, selectedRoom!!.id, checkIn, checkOut)
    }
    val conflict = conflictingRes.isNotEmpty() || conflictingBlks.isNotEmpty()
    val guestReady = selectedGuest != null || guestLastName.isNotBlank()
    val valid = selectedRoom != null && guestReady &&
        checkIn.isNotBlank() && checkOut.isNotBlank() && adults.toDoubleOrNull() != null && !conflict

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.newExternalReservationTitle) },
        text = {
            val extResScrollState = rememberScrollState()
            Box {
            Column(Modifier.fillMaxWidth().verticalScroll(extResScrollState).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Booking.com",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer)
                    Text(s.externalSourceLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f))
                }
                ExposedDropdownMenuBox(expanded = roomExpanded, onExpandedChange = { roomExpanded = it }) {
                    OutlinedTextField(
                        value = selectedRoom?.let { "${s.roomLabel(it.number)} · ${it.typeName}" } ?: s.selectRoomHint,
                        onValueChange = {}, readOnly = true, label = { Text(s.roomFieldLabel) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(roomExpanded) },
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(), singleLine = true
                    )
                    ExposedDropdownMenu(expanded = roomExpanded, onDismissRequest = { roomExpanded = false }) {
                        rooms.forEach { room ->
                            DropdownMenuItem(
                                text = { Text("${s.roomLabel(room.number)} · ${room.typeName} (max ${room.maxGuests})") },
                                onClick = { selectedRoom = room; roomExpanded = false }
                            )
                        }
                    }
                }
                GuestInputSection(
                    guests = guests, selectedGuest = selectedGuest,
                    onSelectedGuestChange = { selectedGuest = it },
                    firstName = guestFirstName, onFirstNameChange = { guestFirstName = it; selectedGuest = null },
                    lastName = guestLastName, onLastNameChange = { guestLastName = it; selectedGuest = null },
                    countryCode = guestCountryCode, onCountryCodeChange = { guestCountryCode = it },
                    phoneNumber = guestPhoneNumber, onPhoneNumberChange = { guestPhoneNumber = it },
                    country = guestCountry, onCountryChange = { guestCountry = it },
                    countryOptions = s.countryNames
                )
                HorizontalDivider()
                ResDateRangePickerFields(
                    checkInLabel = s.checkInLabel, checkIn = checkIn, onCheckInChange = { checkIn = it },
                    checkOutLabel = s.checkOutLabel, checkOut = checkOut, onCheckOutChange = { checkOut = it }
                )
                ConflictWarningBox(selectedRoom?.number ?: "", conflictingRes, conflictingBlks)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = adults, onValueChange = { adults = it },
                        label = { Text(s.adultsLabel) }, singleLine = true, modifier = Modifier.weight(1f)
                    )
                    ExposedDropdownMenuBox(expanded = statusExpanded, onExpandedChange = { statusExpanded = it },
                        modifier = Modifier.weight(1f)) {
                        OutlinedTextField(
                            value = s.statusName(status), onValueChange = {}, readOnly = true,
                            label = { Text(s.statusLabel) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(statusExpanded) },
                            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(), singleLine = true
                        )
                        ExposedDropdownMenu(expanded = statusExpanded, onDismissRequest = { statusExpanded = false }) {
                            RESERVATION_STATUSES.forEach { code ->
                                DropdownMenuItem(text = { Text(s.statusName(code)) },
                                    onClick = { status = code; statusExpanded = false })
                            }
                        }
                    }
                }
                HorizontalDivider()
                OutlinedTextField(
                    value = totalAmountInput, onValueChange = { totalAmountInput = it },
                    label = { Text(s.bookingTotalLabel) },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = externalRefInput, onValueChange = { externalRefInput = it },
                    label = { Text(s.bookingRefLabel) },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                OutlinedTextField(
                    value = noteInput,
                    onValueChange = { noteInput = it },
                    label = { Text(s.notesLabel) },
                    placeholder = { Text(s.notesPlaceholder) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            AppVerticalScrollbar(
                state    = extResScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        val guestId = selectedGuest?.id ?: run {
                            onCreateGuest(CreateGuestRequest(
                                firstName   = guestFirstName.trim().ifBlank { null },
                                lastName    = guestLastName.trim(),
                                countryCode = guestCountryCode.trim().ifBlank { null },
                                phoneNumber = guestPhoneNumber.trim().ifBlank { null },
                                nationality = guestCountry.trim().ifBlank { null }
                            ))?.id
                        } ?: return@launch
                        onConfirm(CreateReservationRequest(
                            hotelId      = hotel.hotelId,
                            roomId       = selectedRoom!!.id,
                            guestId      = guestId,
                            checkInDate  = checkIn.trim(),
                            checkOutDate = checkOut.trim(),
                            status       = status,
                            adults       = adults.trim().toDoubleOrNull() ?: 1.0,
                            totalAmount  = totalAmountInput.toAmountOrNull(),
                            description  = noteInput.trim().ifBlank { null },
                            source       = "external",
                            sourceName   = "Booking.com",
                            externalRef  = externalRefInput.trim().ifBlank { null }
                        ))
                    }
                }, enabled = valid
            ) { Text(s.create) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } }
    )
}

// ─── Edit Reservation dialog ──────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReservationEditDialog(
    existing: ReservationDto,
    rooms: List<RoomDto>,
    guests: List<GuestDto>,
    reservations: List<ReservationDto>,
    blocks: List<RoomBlockDto>,
    priceRules: List<PriceRuleDto>,
    client: HttpClient,
    onDismiss: () -> Unit,
    onConfirm: (UpdateReservationRequest) -> Unit,
    onDelete: () -> Unit,
    onCreateGuest: suspend (CreateGuestRequest) -> GuestDto?,
    onAdjustmentsChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val s = LocalStrings.current
    var selectedRoom     by remember { mutableStateOf(rooms.find { it.id == existing.roomId } ?: rooms.firstOrNull()) }
    var selectedGuest    by remember { mutableStateOf(guests.find { it.id == existing.guestId }) }
    var guestFirstName   by remember { mutableStateOf("") }
    var guestLastName    by remember { mutableStateOf("") }
    var guestCountryCode by remember { mutableStateOf("") }
    var guestPhoneNumber by remember { mutableStateOf("") }
    var guestCountry     by remember { mutableStateOf(s.defaultCountryName) }
    var roomExpanded   by remember { mutableStateOf(false) }
    var statusExpanded by remember { mutableStateOf(false) }
    var checkIn  by remember { mutableStateOf(existing.checkInDate) }
    var checkOut by remember { mutableStateOf(existing.checkOutDate) }
    var adults   by remember { mutableStateOf(formatAdults(existing.adults)) }
    var status   by remember { mutableStateOf(existing.status) }
    var requiresDownPayment    by remember(existing.id) { mutableStateOf(existing.requiresDownPayment) }
    var downPaymentAmountInput by remember(existing.id) { mutableStateOf(existing.downPaymentAmount?.let { "%.2f".format(it) } ?: "") }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val isExternal       = existing.source == "external"
    var externalRefInput    by remember { mutableStateOf(existing.externalRef ?: "") }
    var externalTotalInput  by remember { mutableStateOf(existing.totalAmount?.let { "%.2f".format(it) } ?: "") }
    var adjustments by remember(existing.id) { mutableStateOf(existing.priceAdjustments) }
    var adjAmountInput by remember { mutableStateOf("") }
    var adjDescInput   by remember { mutableStateOf("") }

    val totalGuests = adults.toDoubleOrNull() ?: 1.0
    // Use baked segments when room+dates haven't changed and segments exist
    val useBaked = existing.priceSegments.isNotEmpty() &&
        selectedRoom?.id == existing.roomId &&
        checkIn == existing.checkInDate &&
        checkOut == existing.checkOutDate
    val segments: List<PriceSegment> = remember(selectedRoom?.id, checkIn, checkOut, priceRules, useBaked) {
        if (useBaked) {
            existing.priceSegments.map { seg ->
                PriceSegment(
                    fromDate = LocalDate.parse(seg.fromDate),
                    toDate   = LocalDate.parse(seg.toDate),
                    rule     = seg.priceRuleId?.let { rId -> priceRules.find { it.id == rId } }
                )
            }
        } else {
            buildPriceSegments(priceRules, selectedRoom?.id ?: -1, checkIn, checkOut)
        }
    }
    var segmentPpns by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(segments, useBaked) {
        segmentPpns = if (useBaked) {
            existing.priceSegments.map { "%.2f".format(it.pricePerPersonPerNight) }
        } else {
            segments.map { it.rule?.pricePerPersonPerNight?.let { p -> "%.2f".format(p) } ?: "" }
        }
    }
    // bakedPpns: the ppn saved at booking time, for change detection
    val bakedPpns: List<Double?> = if (useBaked)
        existing.priceSegments.map { it.pricePerPersonPerNight }
    else
        emptyList()
    val computedTotal = segments.indices
        .mapNotNull { i -> segmentPpns.getOrNull(i)?.toAmountOrNull()?.let { it * segments[i].nights * totalGuests } }
        .takeIf { it.size == segments.size && segments.isNotEmpty() }
        ?.sum()
    val adjustmentsSum = adjustments.sumOf { it.amount }
    val origAdjSum = existing.priceAdjustments.sumOf { it.amount }
    val effectiveTotal = computedTotal?.let { it + adjustmentsSum }
        ?: existing.totalAmount?.let { base -> (base - origAdjSum) + adjustmentsSum }

    val conflictingRes = remember(selectedRoom?.id, checkIn, checkOut, reservations) {
        if (selectedRoom == null || checkIn.isBlank() || checkOut.isBlank()) emptyList()
        else conflictingReservations(reservations, selectedRoom!!.id, checkIn, checkOut, excludeId = existing.id)
    }
    val conflictingBlks = remember(selectedRoom?.id, checkIn, checkOut, blocks) {
        if (selectedRoom == null || checkIn.isBlank() || checkOut.isBlank()) emptyList()
        else conflictingBlocks(blocks, selectedRoom!!.id, checkIn, checkOut)
    }
    val conflict = conflictingRes.isNotEmpty() || conflictingBlks.isNotEmpty()
    val guestReady = selectedGuest != null || guestLastName.isNotBlank()
    val valid = selectedRoom != null && guestReady &&
        checkIn.isNotBlank() && checkOut.isNotBlank() && adults.toDoubleOrNull() != null && !conflict

    if (showDeleteConfirm) {
        AppAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(s.deleteReservationTitle(existing.id)) },
            text  = { Text(s.cannotBeUndone) },
            confirmButton = { Button(onClick = onDelete, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text(s.delete) } },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text(s.cancel) } }
        )
        return
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.editReservationTitle(existing.id)) },
        text = {
            val editResScrollState = rememberScrollState()
            Box {
            Column(Modifier.fillMaxWidth().verticalScroll(editResScrollState).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (isExternal) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.tertiaryContainer)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Booking.com",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onTertiaryContainer)
                        Text(s.externalSourceLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f))
                    }
                }
                GuestInputSection(
                    guests = guests,
                    selectedGuest = selectedGuest,
                    onSelectedGuestChange = { selectedGuest = it },
                    firstName = guestFirstName, onFirstNameChange = { guestFirstName = it; selectedGuest = null },
                    lastName = guestLastName, onLastNameChange = { guestLastName = it; selectedGuest = null },
                    countryCode = guestCountryCode, onCountryCodeChange = { guestCountryCode = it },
                    phoneNumber = guestPhoneNumber, onPhoneNumberChange = { guestPhoneNumber = it },
                    country = guestCountry, onCountryChange = { guestCountry = it },
                    countryOptions = s.countryNames
                )
                HorizontalDivider()
                ReservationFormFields(
                    rooms = rooms,
                    selectedRoom = selectedRoom, onRoomChange = { selectedRoom = it },
                    roomExpanded = roomExpanded, onRoomExpandChange = { roomExpanded = it },
                    statusExpanded = statusExpanded, onStatusExpandChange = { statusExpanded = it },
                    checkIn = checkIn, onCheckInChange = { checkIn = it },
                    checkOut = checkOut, onCheckOutChange = { checkOut = it },
                    adults = adults, onAdultsChange = { adults = it },
                    status = status, onStatusChange = { status = it }
                )
                ConflictWarningBox(selectedRoom?.number ?: "", conflictingRes, conflictingBlks)
                if (isExternal) {
                    HorizontalDivider()
                    OutlinedTextField(
                        value = externalRefInput, onValueChange = { externalRefInput = it },
                        label = { Text(s.bookingRefLabel) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = externalTotalInput, onValueChange = { externalTotalInput = it },
                        label = { Text(s.bookingTotalLabel) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                } else {
                HorizontalDivider()
                PriceBreakdownSection(
                    segments    = segments,
                    segmentPpns = segmentPpns,
                    onPpnChange = { i, v -> segmentPpns = segmentPpns.toMutableList().also { it[i] = v } },
                    totalGuests = totalGuests,
                    bakedPpns   = bakedPpns
                )
                // ── Price Adjustments section ─────────────────────────────────
                HorizontalDivider()
                Text(s.priceAdjustmentsTitle, style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (adjustments.isEmpty()) {
                            Text(s.noAdjustments,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            adjustments.forEach { adj ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "%.2f PLN".format(adj.amount),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (adj.amount < 0) MaterialTheme.colorScheme.error
                                                    else MaterialTheme.colorScheme.primary
                                        )
                                        if (!adj.description.isNullOrBlank()) {
                                            Text(
                                                adj.description!!,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    IconButton(onClick = {
                                        scope.launch {
                                            try {
                                                client.delete("$BASE_URL/api/reservations/${existing.id}/price-adjustments/${adj.id}")
                                                adjustments = adjustments.filter { it.id != adj.id }
                                                onAdjustmentsChanged()
                                            } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                                        }
                                    }, modifier = Modifier.size(28.dp)) {
                                        Text("×", style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        // Add adjustment form
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = adjAmountInput,
                                onValueChange = { adjAmountInput = it },
                                label = { Text(s.adjustmentAmountLabel, style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                modifier = Modifier.width(130.dp)
                            )
                            OutlinedTextField(
                                value = adjDescInput,
                                onValueChange = { adjDescInput = it },
                                label = { Text(s.adjustmentDescriptionLabel, style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    val amount = adjAmountInput.toAmountOrNull() ?: return@Button
                                    scope.launch {
                                        try {
                                            val created: ReservationPriceAdjustmentDto = client.post("$BASE_URL/api/reservations/${existing.id}/price-adjustments") {
                                                contentType(ContentType.Application.Json)
                                                setBody(CreatePriceAdjustmentRequest(amount = amount, description = adjDescInput.trim().ifBlank { null }))
                                            }.body()
                                            adjustments = adjustments + created
                                            adjAmountInput = ""; adjDescInput = ""
                                            onAdjustmentsChanged()
                                        } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
                                    }
                                },
                                enabled = adjAmountInput.toAmountOrNull() != null
                            ) { Text(s.add) }
                        }
                        // Totals summary
                        if (computedTotal != null || existing.totalAmount != null) {
                            HorizontalDivider(thickness = 0.5.dp)
                            if (computedTotal != null) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(s.segmentsBaseTotal, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("${"%.2f".format(computedTotal)} PLN",
                                        style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            if (adjustments.isNotEmpty()) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(s.adjustmentsTotal, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("%+.2f PLN".format(adjustmentsSum),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (adjustmentsSum < 0) MaterialTheme.colorScheme.error
                                                else MaterialTheme.colorScheme.primary)
                                }
                                val displayTotal = computedTotal?.let { it + adjustmentsSum }
                                    ?: existing.totalAmount?.let { base ->
                                        val origAdj = existing.priceAdjustments.sumOf { it.amount }
                                        base - origAdj + adjustmentsSum
                                    }
                                if (displayTotal != null) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(s.effectiveTotalLabel, style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold)
                                        Text("${"%.2f".format(displayTotal)} PLN",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().clickable { requiresDownPayment = !requiresDownPayment },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(checked = requiresDownPayment, onCheckedChange = { requiresDownPayment = it })
                    Text(s.requiresDownPayment, style = MaterialTheme.typography.bodyMedium)
                }
                if (requiresDownPayment) {
                    OutlinedTextField(
                        value = downPaymentAmountInput,
                        onValueChange = { downPaymentAmountInput = it },
                        label = { Text(s.downPaymentAmountLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                } // end else (not external)
            }
            AppVerticalScrollbar(
                state    = editResScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        val guestId = selectedGuest?.id ?: run {
                            onCreateGuest(CreateGuestRequest(
                                firstName   = guestFirstName.trim().ifBlank { null },
                                lastName    = guestLastName.trim(),
                                countryCode = guestCountryCode.trim().ifBlank { null },
                                phoneNumber = guestPhoneNumber.trim().ifBlank { null },
                                nationality = guestCountry.trim().ifBlank { null }
                            ))?.id
                        } ?: return@launch
                        val builtSegments = if (!isExternal && segments.size == segmentPpns.size && segments.isNotEmpty()) {
                            segments.indices.mapNotNull { i ->
                                val ppn = segmentPpns.getOrNull(i)?.toAmountOrNull() ?: return@mapNotNull null
                                val ruleId = if (useBaked) existing.priceSegments.getOrNull(i)?.priceRuleId
                                             else segments[i].rule?.id
                                CreatePriceSegmentRequest(
                                    fromDate               = segments[i].fromDate.toString(),
                                    toDate                 = segments[i].toDate.toString(),
                                    pricePerPersonPerNight = ppn,
                                    adults                 = totalGuests,
                                    currency               = "PLN",
                                    priceRuleId            = ruleId
                                )
                            }.takeIf { it.size == segments.size }
                        } else null
                        onConfirm(UpdateReservationRequest(
                            roomId = selectedRoom!!.id, guestId = guestId,
                            checkInDate = checkIn.trim(), checkOutDate = checkOut.trim(), status = status,
                            adults = adults.trim().toDoubleOrNull() ?: 1.0,
                            totalAmount = if (isExternal) externalTotalInput.toAmountOrNull() else effectiveTotal,
                            description = existing.description,
                            requiresDownPayment = if (isExternal) false else requiresDownPayment,
                            downPaymentAmount   = if (isExternal) null else if (requiresDownPayment) downPaymentAmountInput.toAmountOrNull() else null,
                            priceSegments       = if (isExternal) emptyList() else (builtSegments ?: emptyList()),
                            externalRef         = if (isExternal) externalRefInput.trim().ifBlank { null } else null
                        ))
                    }
                }, enabled = valid
            ) { Text(s.save) }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = { showDeleteConfirm = true },
                    colors  = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(s.delete) }
                TextButton(onClick = onDismiss) { Text(s.cancel) }
            }
        }
    )
}

// ─── Shared form composables ──────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReservationFormFields(
    rooms: List<RoomDto>,
    selectedRoom: RoomDto?, onRoomChange: (RoomDto) -> Unit,
    roomExpanded: Boolean, onRoomExpandChange: (Boolean) -> Unit,
    statusExpanded: Boolean, onStatusExpandChange: (Boolean) -> Unit,
    checkIn: String, onCheckInChange: (String) -> Unit,
    checkOut: String, onCheckOutChange: (String) -> Unit,
    adults: String, onAdultsChange: (String) -> Unit,
    status: String, onStatusChange: (String) -> Unit
) {
    val s = LocalStrings.current
    ExposedDropdownMenuBox(expanded = roomExpanded, onExpandedChange = onRoomExpandChange) {
        OutlinedTextField(
            value = selectedRoom?.let { "${s.roomLabel(it.number)} · ${it.typeName}" } ?: s.selectRoomHint,
            onValueChange = {}, readOnly = true, label = { Text(s.roomFieldLabel) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(roomExpanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(), singleLine = true
        )
        ExposedDropdownMenu(expanded = roomExpanded, onDismissRequest = { onRoomExpandChange(false) }) {
            rooms.forEach { room ->
                DropdownMenuItem(
                    text = { Text("${s.roomLabel(room.number)} · ${room.typeName} (max ${room.maxGuests})") },
                    onClick = { onRoomChange(room); onRoomExpandChange(false) }
                )
            }
        }
    }
    ResDateRangePickerFields(
        checkInLabel = s.checkInLabel, checkIn = checkIn, onCheckInChange = onCheckInChange,
        checkOutLabel = s.checkOutLabel, checkOut = checkOut, onCheckOutChange = onCheckOutChange
    )
    OutlinedTextField(adults, onAdultsChange, label = { Text(s.adultsLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    ExposedDropdownMenuBox(expanded = statusExpanded, onExpandedChange = onStatusExpandChange) {
        OutlinedTextField(
            value = s.statusName(status), onValueChange = {}, readOnly = true, label = { Text(s.statusLabel) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(statusExpanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(), singleLine = true
        )
        ExposedDropdownMenu(expanded = statusExpanded, onDismissRequest = { onStatusExpandChange(false) }) {
            RESERVATION_STATUSES.forEach { code ->
                DropdownMenuItem(text = { Text(s.statusName(code)) }, onClick = { onStatusChange(code); onStatusExpandChange(false) })
            }
        }
    }
}

@Composable
private fun PriceBreakdownSection(
    segments: List<PriceSegment>,
    segmentPpns: List<String>,
    onPpnChange: (index: Int, value: String) -> Unit,
    totalGuests: Double,
    bakedPpns: List<Double?> = emptyList()   // original saved ppns — non-null means "show change indicator"
) {
    val s = LocalStrings.current
    if (segments.isEmpty()) return
    val fmt = java.time.format.DateTimeFormatter.ofPattern("d MMM", s.locale)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEachIndexed { i, seg ->
            val ppn      = segmentPpns.getOrElse(i) { "" }
            val ppnValue = ppn.toAmountOrNull()
            val subtotal = if (ppnValue != null) ppnValue * seg.nights * totalGuests else null
            val bakedPpn = bakedPpns.getOrNull(i)
            val rulePpn  = seg.rule?.pricePerPersonPerNight
            // Baked differs from rule → rule was updated since booking
            val ruleChanged = bakedPpn != null && rulePpn != null &&
                Math.abs(rulePpn - bakedPpn) > 0.001

            if (i > 0) HorizontalDivider(thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${seg.fromDate.format(fmt)} – ${seg.toDate.minusDays(1).format(fmt)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "${seg.nights} ${s.nightsAbbr}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (seg.rule != null) {
                        Text(
                            s.priceRuleLine(seg.rule.minNights, seg.rule.maxNights),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (bakedPpn != null) {
                        // baked segment whose rule was deleted
                        Text(s.noMatchingRule,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(s.noMatchingRule,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (ruleChanged) {
                        Text(
                            "rule: ${"%.2f".format(rulePpn)} PLN",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    OutlinedTextField(
                        value         = ppn,
                        onValueChange = { onPpnChange(i, it) },
                        label         = { Text(s.plnPerPersonPerNight) },
                        singleLine    = true,
                        modifier      = Modifier.width(160.dp),
                        isError       = ppn.isNotBlank() && ppnValue == null
                    )
                    if (subtotal != null) {
                        Text(
                            s.priceTotalLine(subtotal),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
            }
        }

        val grandTotal = segments.indices
            .mapNotNull { i -> segmentPpns.getOrNull(i)?.toAmountOrNull()?.let { it * segments[i].nights * totalGuests } }
            .takeIf { it.size == segments.size }
            ?.sum()
        if (grandTotal != null && segments.size > 1) {
            HorizontalDivider()
            Text(
                s.priceTotalLine(grandTotal),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

// ─── Timeline view ────────────────────────────────────────────────────────────

private data class TimelineDragState(val room: RoomDto, val startIdx: Int, val endIdx: Int)

@Composable
private fun ReservationsTimelineView(
    rooms: List<RoomDto>,
    reservations: List<ReservationDto>,
    blocks: List<RoomBlockDto>,
    holidays: List<HolidayDto> = emptyList(),
    settledChannelResIds: Set<Int> = emptySet(),
    year: Int,
    month: Int,
    scale: TimelineScale,
    onScaleChange: (TimelineScale) -> Unit,
    centerDays: Int,
    jumpRequest: JumpRequest? = null,
    onVisibleMonthChange: (year: Int, month: Int) -> Unit = { _, _ -> },
    onEditRequest: (ReservationDto) -> Unit,
    onBlockClick: (RoomBlockDto) -> Unit,
    dragMode: DragMode = DragMode.Reservation,
    onDragModeChange: (DragMode) -> Unit = {},
    hiddenStatuses: Set<String> = emptySet(),
    onHiddenStatusesChange: (Set<String>) -> Unit = {},
    dayWidthPx: Float = 40f,
    onDayWidthPxChange: (Float) -> Unit = {},
    rowHeightPx: Float = 34f,
    onRowHeightPxChange: (Float) -> Unit = {},
    labelWidthPx: Float = 96f,
    onLabelWidthPxChange: (Float) -> Unit = {},
    showRoomType: Boolean = true,
    compact: Boolean = false,
    readOnly: Boolean = false,
    periodLabel: String = "",
    showNav: Boolean = false,
    onNavBack: () -> Unit = {},
    onNavForward: () -> Unit = {},
    onOpenSidebar: () -> Unit = {},
    onNewReservation: () -> Unit = {},
    onNewExternal: () -> Unit = {},
    onBlockRoom: () -> Unit = {},
    onBlockRequest: (room: RoomDto, checkIn: LocalDate, checkOut: LocalDate) -> Unit = { _, _, _ -> },
    onCreateRequest: (room: RoomDto, checkIn: LocalDate, checkOut: LocalDate) -> Unit,
    onCreateExternalRequest: (room: RoomDto, checkIn: LocalDate, checkOut: LocalDate) -> Unit = { _, _, _ -> }
) {
    val s             = LocalStrings.current
    val scope         = rememberCoroutineScope()
    var dragState     by remember { mutableStateOf<TimelineDragState?>(null) }
    var hoveredRoomId by remember { mutableStateOf<Int?>(null) }
    var hoveredDayIdx by remember { mutableStateOf<Int?>(null) }
    var showOptions   by remember { mutableStateOf(false) }
    var compactMenuExpanded by remember { mutableStateOf(false) }
    var viewportWidthPx by remember { mutableStateOf(0) }
    var halfShift     by remember { mutableStateOf(false) }
    var showCancelled by remember { mutableStateOf(false) }
    // Round to an integer pixel so that (DAY_W * n) == n individual DAY_W cells,
    // preventing month-header dividers from drifting out of sync with day columns.
    val density      = LocalDensity.current
    val DAY_W        = with(density) { dayWidthPx.dp.roundToPx().toDp() }
    val today        = LocalDate.now()

    // Continuous scale: first day of the sliding window (window length is CONT_WINDOW).
    var contStart by remember { mutableStateOf(today.minusDays(CONT_BACK.toLong())) }
    // year/month only shape the Month and Year scales; keying on them otherwise would
    // rebuild the day list every time the continuous view reports a new visible month.
    val periodYear  = if (scale == TimelineScale.Month || scale == TimelineScale.Year) year else 0
    val periodMonth = if (scale == TimelineScale.Month) month else 0

    // All days in view
    val days: List<LocalDate> = remember(periodYear, periodMonth, scale, centerDays, contStart) {
        when (scale) {
            TimelineScale.Continuous -> (0 until CONT_WINDOW).map { contStart.plusDays(it.toLong()) }
            TimelineScale.Month -> {
                val n = LocalDate.of(year, month, 1).lengthOfMonth()
                (1..n).map { LocalDate.of(year, month, it) }
            }
            TimelineScale.Year  -> buildList {
                val decLen = LocalDate.of(year - 1, 12, 1).lengthOfMonth()
                addAll((1..decLen).map { LocalDate.of(year - 1, 12, it) })
                (1..12).forEach { m ->
                    val n = LocalDate.of(year, m, 1).lengthOfMonth()
                    addAll((1..n).map { LocalDate.of(year, m, it) })
                }
                val janLen = LocalDate.of(year + 1, 1, 1).lengthOfMonth()
                addAll((1..janLen).map { LocalDate.of(year + 1, 1, it) })
            }
            TimelineScale.Center -> {
                val start = today.minusDays(centerDays.toLong())
                val totalDays = centerDays * 2 + 1
                (0 until totalDays).map { start.plusDays(it.toLong()) }
            }
        }
    }
    // Month label segments — shown for Year and Center scales
    val monthSegments: List<Pair<String, Int>> = remember(periodYear, scale, centerDays, contStart, s.locale) {
        when (scale) {
            TimelineScale.Continuous -> {
                // Same as Center, but with the year — the range spans several.
                val end = contStart.plusDays((CONT_WINDOW - 1).toLong())
                val segments = mutableListOf<Pair<String, Int>>()
                var d = contStart
                while (!d.isAfter(end)) {
                    val monthEnd   = d.with(TemporalAdjusters.lastDayOfMonth())
                    val clampedEnd = if (monthEnd.isAfter(end)) end else monthEnd
                    val count      = ChronoUnit.DAYS.between(d, clampedEnd).toInt() + 1
                    segments += "${Month.of(d.monthValue).getDisplayName(java.time.format.TextStyle.SHORT, s.locale)} ${d.year}" to count
                    d = clampedEnd.plusDays(1)
                }
                segments
            }
            TimelineScale.Year -> buildList {
                add(Month.DECEMBER.getDisplayName(java.time.format.TextStyle.SHORT, s.locale) to LocalDate.of(year - 1, 12, 1).lengthOfMonth())
                (1..12).forEach { m -> add(Month.of(m).getDisplayName(java.time.format.TextStyle.SHORT, s.locale) to LocalDate.of(year, m, 1).lengthOfMonth()) }
                add(Month.JANUARY.getDisplayName(java.time.format.TextStyle.SHORT, s.locale) to LocalDate.of(year + 1, 1, 1).lengthOfMonth())
            }
            TimelineScale.Center -> {
                val start = today.minusDays(centerDays.toLong())
                val end   = today.plusDays(centerDays.toLong())
                val segments = mutableListOf<Pair<String, Int>>()
                var d = start
                while (!d.isAfter(end)) {
                    val monthEnd   = d.with(TemporalAdjusters.lastDayOfMonth())
                    val clampedEnd = if (monthEnd.isAfter(end)) end else monthEnd
                    val count      = ChronoUnit.DAYS.between(d, clampedEnd).toInt() + 1
                    segments += Month.of(d.monthValue).getDisplayName(java.time.format.TextStyle.SHORT, s.locale) to count
                    d = clampedEnd.plusDays(1)
                }
                segments
            }
            else -> emptyList()
        }
    }

    val dateStart    = days.first()
    val dateEnd      = days.last()
    val totalWidth   = DAY_W * days.size

    // Departures (check-outs) per calendar day — shown as a badge above the day header.
    // Counts real check-outs regardless of the status legend filter; cancelled / no_show don't leave.
    val departuresByDay: Map<LocalDate, Int> = remember(reservations) {
        val skip = setOf("cancelled", "no_show")
        reservations.asSequence()
            .filter { it.status !in skip }
            .mapNotNull { runCatching { LocalDate.parse(it.checkOutDate) }.getOrNull() }
            .groupingBy { it }
            .eachCount()
    }
    val showDepBadges = scale != TimelineScale.Year && dayWidthPx >= 22f &&
        days.any { (departuresByDay[it] ?: 0) > 0 }

    val fs           = density.fontScale
    val ROW_H        = rowHeightPx.dp * fs
    val LANE_H       = (rowHeightPx - 4f).dp * fs
    val SPLIT_ROW_H  = LANE_H * 2
    val MONTH_ROW_H  = 18.dp * fs
    val DAY_ROW_H    = (if (showDepBadges) 62.dp else 46.dp) * fs
    val HEAD_H       = if (scale == TimelineScale.Month) DAY_ROW_H else MONTH_ROW_H + DAY_ROW_H
    val LABEL_W      = labelWidthPx.dp * fs
    val BAND_H       = (rowHeightPx - 12f).dp * fs

    val visibleReservations = remember(reservations, hiddenStatuses) {
        if (hiddenStatuses.isEmpty()) reservations
        else reservations.filter { it.status !in hiddenStatuses }
    }
    val resByRoom    = remember(visibleReservations) { visibleReservations.groupBy { it.roomId } }
    val blocksByRoom = remember(blocks) { blocks.groupBy { it.roomId } }
    val holidayMap: Map<LocalDate, HolidayDto> = remember(holidays, dateStart, dateEnd) {
        buildMap {
            holidays.forEach { h ->
                val from = maxOf(LocalDate.parse(h.fromDate), dateStart)
                val to   = minOf(LocalDate.parse(h.toDate), dateEnd)
                if (!from.isAfter(to)) {
                    var d = from
                    while (!d.isAfter(to)) {
                        putIfAbsent(d, h)
                        d = d.plusDays(1)
                    }
                }
            }
        }
    }
    var expandedRoomId  by remember { mutableStateOf<Int?>(null) }
    // Per-room expanded band height: base content + 15dp per optional row (DP, note)
    val expandedBandHByRoom = remember(reservations, rooms) {
        val cancelSet = setOf("cancelled", "no_show")
        rooms.associate { room ->
            val activeRoomRes = reservations.filter { it.roomId == room.id && it.status !in cancelSet }
            val hasDP   = activeRoomRes.any { it.requiresDownPayment }
            val hasNote = activeRoomRes.any { it.description?.isNotBlank() == true }
            room.id to (84 + ((if (hasDP) 1 else 0) + (if (hasNote) 1 else 0)) * 15)
        }
    }
    val hScroll      = rememberScrollState()
    val vScroll      = rememberScrollState()
    val divColor     = MaterialTheme.colorScheme.outlineVariant

    // Scrolls so `date` is centred (or at the left edge). On the continuous scale a date
    // outside (or too close to the edge of) the window re-anchors the window around it first.
    suspend fun scrollToDate(date: LocalDate, center: Boolean, animate: Boolean) {
        val dayPx = with(density) { dayWidthPx.dp.roundToPx() }
        var start = dateStart
        var end   = dateEnd
        var anim  = animate
        if (scale == TimelineScale.Continuous) {
            start = contStart
            end   = contStart.plusDays((CONT_WINDOW - 1).toLong())
            if (date.isBefore(start.plusDays(CONT_MARGIN.toLong())) ||
                date.isAfter(end.minusDays(CONT_MARGIN.toLong()))) {
                start = date.minusDays(CONT_BACK.toLong())
                end   = start.plusDays((CONT_WINDOW - 1).toLong())
                contStart = start   // same width, so the offset below is valid right away
                anim = false
            }
        }
        if (date.isBefore(start) || date.isAfter(end)) { hScroll.scrollTo(0); return }
        val dayOffset = ChronoUnit.DAYS.between(start, date).toInt()
        val target = (if (center) dayOffset * dayPx - viewportWidthPx / 2 + dayPx / 2
                      else dayOffset * dayPx).coerceAtLeast(0)
        if (anim) hScroll.animateScrollTo(target) else hScroll.scrollTo(target)
    }

    // Scroll to today when scale or period changes (the continuous scale tracks its own
    // position, so the month it reports back must not trigger this).
    LaunchedEffect(scale, periodYear, periodMonth, centerDays) {
        scrollToDate(today, center = true, animate = false)
    }

    // Month/year picker requests. A request made before this view was composed is stale.
    var handledJumpSeq by remember { mutableStateOf(jumpRequest?.seq ?: 0) }
    LaunchedEffect(jumpRequest) {
        val req = jumpRequest ?: return@LaunchedEffect
        if (req.seq == handledJumpSeq) return@LaunchedEffect
        handledJumpSeq = req.seq
        if (scale == TimelineScale.Continuous || scale == TimelineScale.Year)
            scrollToDate(req.date, center = false, animate = false)
    }

    // Continuous scale: slide the window near either edge and report the visible month.
    val latestOnVisibleMonthChange = rememberUpdatedState(onVisibleMonthChange)
    LaunchedEffect(scale, dayWidthPx) {
        if (scale != TimelineScale.Continuous) return@LaunchedEffect
        val dayPx = with(density) { dayWidthPx.dp.roundToPx() }.coerceAtLeast(1)
        snapshotFlow { hScroll.value to hScroll.maxValue }.collect { (v, max) ->
            // Month of the day just inside the left edge — matches where a jump puts the 1st.
            val leftDate = contStart.plusDays(((v + dayPx * 2) / dayPx).toLong())
            latestOnVisibleMonthChange.value(leftDate.year, leftDate.monthValue)

            if (max <= 0 || max == Int.MAX_VALUE || dragState != null) return@collect
            val marginPx = CONT_MARGIN * dayPx
            val chunkPx  = CONT_CHUNK * dayPx
            // The window needs room for both margins plus a chunk, or it would oscillate.
            if (max < 2 * marginPx + chunkPx) return@collect
            if (v > max - marginPx) {
                contStart = contStart.plusDays(CONT_CHUNK.toLong())
                hScroll.dispatchRawDelta(-chunkPx.toFloat())
            } else if (v < marginPx) {
                contStart = contStart.minusDays(CONT_CHUNK.toLong())
                hScroll.dispatchRawDelta(chunkPx.toFloat())
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        // ── Controls ──────────────────────────────────────────────────────────
        // Compact (landscape phone): this whole bar moves into the corner overflow
        // menu drawn in the date header below, so the grid gets the full height.
        if (!compact) Column(
            Modifier.fillMaxWidth().padding(bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Always-visible row: today, cancelled, drag mode, options toggle
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Today button
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable {
                            scope.launch { scrollToDate(today, center = true, animate = true) }
                        }
                        .padding(horizontal = 10.dp, vertical = if (compact) 2.dp else 5.dp)
                ) {
                    Text(s.today, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Show/hide cancelled
                val cancelBtnColor = if (showCancelled) MaterialTheme.colorScheme.errorContainer
                                     else MaterialTheme.colorScheme.surfaceVariant
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(cancelBtnColor)
                        .clickable { showCancelled = !showCancelled }
                        .padding(horizontal = 10.dp, vertical = if (compact) 2.dp else 5.dp)
                ) {
                    Text(
                        if (showCancelled) s.hideCancelled else s.showCancelled,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (showCancelled) MaterialTheme.colorScheme.onErrorContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // Drag mode (desktop only)
                if (!IS_ANDROID) {
                    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                        listOf(
                            DragMode.Reservation to s.dragModeReservation,
                            DragMode.External    to s.dragModeExternal,
                            DragMode.Block       to s.dragModeBlock
                        ).forEach { (mode, label) ->
                            val sel = dragMode == mode
                            val bg = when {
                                !sel                      -> Color.Transparent
                                mode == DragMode.Block    -> Color(0xFF607D8B)
                                mode == DragMode.External -> MaterialTheme.colorScheme.tertiary
                                else                      -> MaterialTheme.colorScheme.primary
                            }
                            val fg = when {
                                !sel                      -> MaterialTheme.colorScheme.onSurfaceVariant
                                mode == DragMode.Block    -> Color.White
                                mode == DragMode.External -> MaterialTheme.colorScheme.onTertiary
                                else                      -> MaterialTheme.colorScheme.onPrimary
                            }
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(bg)
                                    .clickable { onDragModeChange(mode) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(label, style = MaterialTheme.typography.labelMedium, color = fg)
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                // Options toggle
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(
                            if (showOptions) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .clickable { showOptions = !showOptions }
                        .padding(horizontal = 10.dp, vertical = if (compact) 2.dp else 5.dp)
                ) {
                    Text(
                        if (showOptions) "▲" else "▼",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (showOptions) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Collapsible options panel: scale, half-shift, width, height
            if (showOptions) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Scale pill
                    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                        listOf(TimelineScale.Continuous to s.scaleContinuous, TimelineScale.Center to s.scaleCenter, TimelineScale.Month to s.scaleMonth, TimelineScale.Year to s.scaleYear).forEach { (sc, label) ->
                            val sel = scale == sc
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (sel) MaterialTheme.colorScheme.secondary else Color.Transparent)
                                    .clickable { onScaleChange(sc) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(label, style = MaterialTheme.typography.labelMedium,
                                    color = if (sel) MaterialTheme.colorScheme.onSecondary
                                            else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    // Half-shift pill
                    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                        listOf(false to s.fullDay, true to s.halfShiftLabel).forEach { (v, label) ->
                            val sel = halfShift == v
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (sel) MaterialTheme.colorScheme.tertiary else Color.Transparent)
                                    .clickable { halfShift = v }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(label, style = MaterialTheme.typography.labelMedium,
                                    color = if (sel) MaterialTheme.colorScheme.onTertiary
                                            else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                // Width / height / label-width sliders
                listOf(
                    Triple(s.widthLabel,      dayWidthPx,   onDayWidthPxChange)   to (16f..80f),
                    Triple(s.heightLabel,     rowHeightPx,  onRowHeightPxChange)  to (24f..72f),
                    Triple(s.labelWidthLabel, labelWidthPx, onLabelWidthPxChange) to (40f..160f)
                ).forEach { (triple, range) ->
                    val (label, value, onChange) = triple
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(48.dp))
                        Slider(value = value, onValueChange = onChange,
                            valueRange = range, modifier = Modifier.weight(1f))
                        Text("${value.toInt()}", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(28.dp))
                    }
                }
                // Status filter chips
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    STATUS_PALETTE.entries.forEach { (status, colors) ->
                        val (bg, fg) = colors
                        val hidden = status in hiddenStatuses
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (hidden) Color.Transparent else bg)
                                .border(
                                    width = 1.dp,
                                    color = fg.copy(alpha = if (hidden) 0.35f else 0f),
                                    shape = RoundedCornerShape(4.dp)
                                )
                                .clickable {
                                    onHiddenStatusesChange(
                                        if (hidden) hiddenStatuses - status
                                        else        hiddenStatuses + status
                                    )
                                }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                s.statusName(status),
                                style = MaterialTheme.typography.labelSmall,
                                color = fg.copy(alpha = if (hidden) 0.35f else 1f)
                            )
                        }
                    }
                }
            }
        }

        // ── Date header (sticky top) ──────────────────────────────────────────
        Row(Modifier.fillMaxWidth().height(HEAD_H)) {
            if (compact) {
                Box(Modifier.width(LABEL_W).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable(onClick = onOpenSidebar),
                            contentAlignment = Alignment.Center
                        ) {
                            HamburgerIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                        }
                        Box {
                            Box(
                                Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        if (compactMenuExpanded) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable { compactMenuExpanded = true },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "⋮", style = MaterialTheme.typography.titleMedium,
                                    color = if (compactMenuExpanded) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DropdownMenu(expanded = compactMenuExpanded, onDismissRequest = { compactMenuExpanded = false }) {
                                if (readOnly) {
                                    DropdownMenuItem(text = { Text(s.viewOnlyBadge) }, onClick = {}, enabled = false)
                                    HorizontalDivider()
                                }
                                DropdownMenuItem(text = { Text(s.newReservationBtn) },
                                    enabled = readOnly || rooms.isNotEmpty(),
                                    onClick = { compactMenuExpanded = false; onNewReservation() })
                                DropdownMenuItem(text = { Text(s.newExternalBtn) },
                                    enabled = readOnly || rooms.isNotEmpty(),
                                    onClick = { compactMenuExpanded = false; onNewExternal() })
                                DropdownMenuItem(text = { Text(s.blockRoomBtn) },
                                    enabled = readOnly || rooms.isNotEmpty(),
                                    onClick = { compactMenuExpanded = false; onBlockRoom() })
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(s.today) }, onClick = {
                                    compactMenuExpanded = false
                                    scope.launch { scrollToDate(today, center = true, animate = true) }
                                })
                                DropdownMenuItem(
                                    text = { Text(if (showCancelled) s.hideCancelled else s.showCancelled) },
                                    onClick = { showCancelled = !showCancelled }
                                )
                                if (showNav) {
                                    HorizontalDivider()
                                    Row(
                                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        IconButton(onClick = onNavBack, Modifier.size(28.dp)) {
                                            Text("◀", style = MaterialTheme.typography.labelLarge)
                                        }
                                        Text(periodLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        IconButton(onClick = onNavForward, Modifier.size(28.dp)) {
                                            Text("▶", style = MaterialTheme.typography.labelLarge)
                                        }
                                    }
                                }
                                HorizontalDivider()
                                Column(Modifier.width(260.dp).padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        // Scale pill
                                        Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                            listOf(TimelineScale.Continuous to s.scaleContinuous, TimelineScale.Center to s.scaleCenter, TimelineScale.Month to s.scaleMonth, TimelineScale.Year to s.scaleYear).forEach { (sc, label) ->
                                                val sel = scale == sc
                                                Box(
                                                    Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(if (sel) MaterialTheme.colorScheme.secondary else Color.Transparent)
                                                        .clickable { onScaleChange(sc) }
                                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                                ) {
                                                    Text(label, style = MaterialTheme.typography.labelSmall,
                                                        color = if (sel) MaterialTheme.colorScheme.onSecondary
                                                                else MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            }
                                        }
                                        // Half-shift pill
                                        Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                            listOf(false to s.fullDay, true to s.halfShiftLabel).forEach { (v, label) ->
                                                val sel = halfShift == v
                                                Box(
                                                    Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(if (sel) MaterialTheme.colorScheme.tertiary else Color.Transparent)
                                                        .clickable { halfShift = v }
                                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                                ) {
                                                    Text(label, style = MaterialTheme.typography.labelSmall,
                                                        color = if (sel) MaterialTheme.colorScheme.onTertiary
                                                                else MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            }
                                        }
                                    }
                                    // Width / height / label-width sliders
                                    listOf(
                                        Triple(s.widthLabel,      dayWidthPx,   onDayWidthPxChange)   to (16f..80f),
                                        Triple(s.heightLabel,     rowHeightPx,  onRowHeightPxChange)  to (24f..72f),
                                        Triple(s.labelWidthLabel, labelWidthPx, onLabelWidthPxChange) to (40f..160f)
                                    ).forEach { (triple, range) ->
                                        val (label, value, onChange) = triple
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(label, style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.width(48.dp))
                                            Slider(value = value, onValueChange = onChange,
                                                valueRange = range, modifier = Modifier.weight(1f))
                                            Text("${value.toInt()}", style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.width(28.dp))
                                        }
                                    }
                                    // Status filter chips
                                    Row(
                                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        STATUS_PALETTE.entries.forEach { (status, colors) ->
                                            val (bg, fg) = colors
                                            val hidden = status in hiddenStatuses
                                            Box(
                                                Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(if (hidden) Color.Transparent else bg)
                                                    .border(
                                                        width = 1.dp,
                                                        color = fg.copy(alpha = if (hidden) 0.35f else 0f),
                                                        shape = RoundedCornerShape(4.dp)
                                                    )
                                                    .clickable {
                                                        onHiddenStatusesChange(
                                                            if (hidden) hiddenStatuses - status
                                                            else        hiddenStatuses + status
                                                        )
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                                            ) {
                                                Text(
                                                    s.statusName(status),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = fg.copy(alpha = if (hidden) 0.35f else 1f)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Box(Modifier.width(LABEL_W).fillMaxHeight())
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(divColor))
            Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
                Column(Modifier.width(totalWidth)) {
                    // Month label row (year and center scales)
                    if (scale != TimelineScale.Month) {
                        Row(Modifier.fillMaxWidth().height(MONTH_ROW_H)) {
                            monthSegments.forEach { (name, count) ->
                                Box(
                                    Modifier
                                        .width(DAY_W * count)
                                        .fillMaxHeight()
                                        .drawBehind {
                                            drawLine(divColor, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
                                            drawLine(divColor, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        name,
                                        style     = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        textAlign = TextAlign.Center,
                                        maxLines  = 1,
                                        overflow  = TextOverflow.Ellipsis,
                                        modifier  = Modifier.fillMaxWidth().padding(horizontal = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                    // Day number row
                    Row(Modifier.fillMaxWidth().height(DAY_ROW_H)) {
                        days.forEach { day ->
                            val isToday      = day == today
                            val isWeekend    = day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY
                            val holidayForDay = holidayMap[day]
                            val isHoliday = holidayForDay != null
                            val depCount     = departuresByDay[day] ?: 0
                            val showDepBadge = showDepBadges && depCount > 0

                            AppTooltipArea(
                                tooltip = {
                                    if (holidayForDay != null || depCount > 0) {
                                        Surface(
                                            shape           = RoundedCornerShape(4.dp),
                                            shadowElevation = 8.dp,
                                            color           = MaterialTheme.colorScheme.inverseSurface
                                        ) {
                                            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                                                if (holidayForDay != null) {
                                                    Text(
                                                        holidayForDay.name,
                                                        style    = MaterialTheme.typography.labelSmall,
                                                        color    = MaterialTheme.colorScheme.inverseOnSurface,
                                                        maxLines = 2
                                                    )
                                                }
                                                if (depCount > 0) {
                                                    Text(
                                                        "${s.departures}: $depCount",
                                                        style    = MaterialTheme.typography.labelSmall,
                                                        color    = MaterialTheme.colorScheme.inverseOnSurface,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            ) {
                                val todayLineColor = MaterialTheme.colorScheme.primary
                                Column(
                                    Modifier.width(DAY_W).fillMaxHeight()
                                        .background(when {
                                            isToday   -> MaterialTheme.colorScheme.primaryContainer
                                            isHoliday -> HOLIDAY_COLOR.copy(alpha = 0.50f)
                                            isWeekend -> MaterialTheme.colorScheme.surfaceVariant
                                            else      -> Color.Transparent
                                        })
                                        .drawBehind {
                                            if (isToday) {
                                                drawLine(todayLineColor, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 2f)
                                                drawLine(todayLineColor, Offset(size.width, 0f), Offset(size.width, size.height), strokeWidth = 2f)
                                            } else {
                                                drawLine(divColor, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
                                            }
                                        }
                                        .padding(top = 5.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, s.locale).take(
                                            if (scale == TimelineScale.Year) 1 else 2
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when {
                                            isToday   -> MaterialTheme.colorScheme.onPrimaryContainer
                                            isWeekend -> MaterialTheme.colorScheme.error.copy(alpha = 0.65f)
                                            else      -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        day.dayOfMonth.toString(),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                                        color = when {
                                            isToday   -> MaterialTheme.colorScheme.onPrimaryContainer
                                            isWeekend -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                                            else      -> MaterialTheme.colorScheme.onSurface
                                        }
                                    )
                                    if (showDepBadge) {
                                        Spacer(Modifier.height(3.dp))
                                        Box(
                                            Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(MaterialTheme.colorScheme.tertiary)
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                depCount.toString(),
                                                style      = MaterialTheme.typography.labelSmall,
                                                fontSize   = 9.sp,
                                                lineHeight = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color      = MaterialTheme.colorScheme.onTertiary,
                                                maxLines   = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                // Column highlight overlay — single box, doesn't touch per-cell tooltips
                hoveredDayIdx?.let { idx ->
                    Box(
                        Modifier
                            .offset(x = DAY_W * idx)
                            .width(DAY_W)
                            .height(HEAD_H)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
                    )
                }
            }
        }
        HorizontalDivider()

        // ── Room rows ─────────────────────────────────────────────────────────
        Row(Modifier.weight(1f).fillMaxWidth()) {
            // Sticky left labels (vertical scroll only)
            Column(Modifier.width(LABEL_W).fillMaxHeight().verticalScroll(vScroll)) {
                rooms.forEach { room ->
                    val isExpanded = expandedRoomId == room.id
                    val expandedBandH = (expandedBandHByRoom[room.id] ?: 84).dp * fs
                    val expandedRowH  = expandedBandH + 12.dp * fs
                    val rowH by animateDpAsState(
                        targetValue = when {
                            isExpanded    -> expandedRowH
                            showCancelled -> SPLIT_ROW_H
                            else          -> ROW_H
                        },
                        label = "label_${room.id}"
                    )
                    Box(
                        Modifier
                            .height(rowH)
                            .fillMaxWidth()
                            .background(
                                if (hoveredRoomId == room.id) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                                else Color.Transparent
                            )
                            .clickable { expandedRoomId = if (expandedRoomId == room.id) null else room.id },
                        contentAlignment = Alignment.TopStart
                    ) {
                        Row(
                            Modifier.height(ROW_H).fillMaxWidth().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("${s.roomAbbr} ${room.number}", style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium, maxLines = 1)
                                if (showRoomType) {
                                    Text(room.typeName, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Text(
                                if (isExpanded) "▲" else "▼",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                    HorizontalDivider()
                }
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(divColor))

            // Scrollable content with scrollbars overlaid
            Box(Modifier.weight(1f).fillMaxHeight()
                .onGloballyPositioned { viewportWidthPx = it.size.width }) {
                // Main scrollable content
                Box(
                    Modifier.fillMaxSize()
                        .run {
                            if (IS_ANDROID) {
                                pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        hScroll.dispatchRawDelta(-dragAmount.x)
                                        vScroll.dispatchRawDelta(-dragAmount.y)
                                    }
                                }
                                    .verticalScroll(vScroll, enabled = false)
                                    .horizontalScroll(hScroll, enabled = false)
                            } else {
                                verticalScroll(vScroll).horizontalScroll(hScroll)
                            }
                        }
                ) {
                    val latestReservations = rememberUpdatedState(reservations)
                    val latestBlocks = rememberUpdatedState(blocks)
                    // The continuous scale slides its window without changing days.size, so the
                    // drag handler below (keyed on size) must read the current list, not a captured one.
                    val latestDays = rememberUpdatedState(days)
                    Column(Modifier.width(totalWidth)) {
                        rooms.forEach { room ->
                            val isExpanded = expandedRoomId == room.id
                            val expandedBandH = (expandedBandHByRoom[room.id] ?: 84).dp * fs
                            val expandedRowH  = expandedBandH + 12.dp * fs
                            val rowH by animateDpAsState(
                                targetValue = when {
                                    isExpanded    -> expandedRowH
                                    showCancelled -> SPLIT_ROW_H
                                    else          -> ROW_H
                                },
                                label = "content_${room.id}"
                            )

                            // ── Filter reservations for this room ──────────────
                            val cancelStatuses = setOf("cancelled", "no_show")
                            val allRoomRes = (resByRoom[room.id] ?: emptyList()).filter { res ->
                                val co = LocalDate.parse(res.checkOutDate)
                                val ci = LocalDate.parse(res.checkInDate)
                                // Without half-shift, checkout on dateStart = nothing shown
                                val coVisible = if (halfShift) !co.isBefore(dateStart) else co.isAfter(dateStart)
                                coVisible && !ci.isAfter(dateEnd)
                            }
                            val activeRes    = allRoomRes.filter { it.status !in cancelStatuses }
                            val cancelledRes = if (showCancelled) allRoomRes.filter { it.status in cancelStatuses }
                                              else emptyList()

                            // ── Band geometry helper (halfShift-aware) ─────────
                            // Returns (bLeft, bWidth, leftRounded, rightRounded) or null if invisible
                            fun bandGeo(from: LocalDate, to: LocalDate): Array<Any>? {
                                return if (halfShift) {
                                    val inOff  = ChronoUnit.DAYS.between(dateStart, from).toInt()
                                    val outOff = ChronoUnit.DAYS.between(dateStart, to).toInt()
                                    val startFrac = (inOff + 0.5f).coerceAtLeast(0f)
                                    val endFrac   = (outOff + 0.5f).coerceAtMost(days.size.toFloat())
                                    if (endFrac <= startFrac) null
                                    else arrayOf(
                                        DAY_W * startFrac + 1.dp,
                                        DAY_W * (endFrac - startFrac) - 2.dp,
                                        inOff >= 0,                 // left cap: checkIn visible
                                        outOff <= days.size - 1     // right cap: checkOut visible
                                    )
                                } else {
                                    // Full-day mode: band covers check-in (inclusive) to
                                    // check-out (exclusive). Last visible column = checkOut - 1.
                                    val lastNight = to.minusDays(1)
                                    val clampFrom = if (from.isBefore(dateStart)) dateStart else from
                                    val clampTo   = if (lastNight.isAfter(dateEnd)) dateEnd else lastNight
                                    if (clampTo.isBefore(clampFrom)) return@bandGeo null
                                    val startOff  = ChronoUnit.DAYS.between(dateStart, clampFrom).toInt()
                                    val endOff    = ChronoUnit.DAYS.between(dateStart, clampTo).toInt()
                                    arrayOf(
                                        DAY_W * startOff + 1.dp,
                                        DAY_W * (endOff - startOff + 1) - 2.dp,
                                        from == clampFrom,
                                        lastNight == clampTo  // right cap: last night is within view
                                    )
                                }
                            }

                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(rowH)
                                    .pointerInput(room.id, DAY_W, days.size, halfShift) {
                                        if (IS_ANDROID) return@pointerInput
                                        awaitPointerEventScope {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                when (event.type) {
                                                    PointerEventType.Move -> {
                                                        val x = event.changes.first().position.x
                                                        val raw = if (halfShift)
                                                            ((x / DAY_W.toPx()) - 0.5f).toInt()
                                                        else
                                                            (x / DAY_W.toPx()).toInt()
                                                        hoveredRoomId = room.id
                                                        hoveredDayIdx = raw.coerceIn(0, days.size - 1)
                                                    }
                                                    PointerEventType.Exit -> {
                                                        if (hoveredRoomId == room.id) {
                                                            hoveredRoomId = null
                                                            hoveredDayIdx = null
                                                        }
                                                    }
                                                    else -> {}
                                                }
                                            }
                                        }
                                    }
                                    .pointerInput(room.id, DAY_W, days.size, halfShift, dragMode) {
                                        if (IS_ANDROID) return@pointerInput
                                        fun toIdx(x: Float): Int {
                                            val raw = if (halfShift)
                                                ((x / DAY_W.toPx()) - 0.5f).toInt()
                                            else
                                                (x / DAY_W.toPx()).toInt()
                                            return raw.coerceIn(0, days.size - 1)
                                        }
                                        detectHorizontalDragGestures(
                                            onDragStart = { offset ->
                                                dragState = TimelineDragState(room, toIdx(offset.x), toIdx(offset.x))
                                            },
                                            onHorizontalDrag = { change, _ ->
                                                change.consume()
                                                dragState = dragState?.copy(endIdx = toIdx(change.position.x))
                                            },
                                            onDragEnd = {
                                                dragState?.let { ds ->
                                                    val s        = minOf(ds.startIdx, ds.endIdx)
                                                    val e        = maxOf(ds.startIdx, ds.endIdx)
                                                    val checkIn  = latestDays.value[s]
                                                    val checkOut = latestDays.value[e].plusDays(1)
                                                    val curRes   = latestReservations.value
                                                    val curBlks  = latestBlocks.value
                                                    when (dragMode) {
                                                        DragMode.Block -> {
                                                            val noResConflict = !hasReservationConflict(
                                                                curRes, ds.room.id,
                                                                checkIn.toString(), checkOut.toString()
                                                            )
                                                            val noBlockConflict = !hasBlockConflict(
                                                                curBlks, ds.room.id,
                                                                checkIn.toString(), checkOut.toString()
                                                            )
                                                            if (noResConflict && noBlockConflict)
                                                                onBlockRequest(ds.room, checkIn, checkOut)
                                                        }
                                                        DragMode.External -> {
                                                            val noConflict = !hasReservationConflict(
                                                                curRes, ds.room.id,
                                                                checkIn.toString(), checkOut.toString()
                                                            ) && !hasBlockConflict(
                                                                curBlks, ds.room.id,
                                                                checkIn.toString(), checkOut.toString()
                                                            )
                                                            if (noConflict) onCreateExternalRequest(ds.room, checkIn, checkOut)
                                                        }
                                                        DragMode.Reservation -> {
                                                            val noConflict = !hasReservationConflict(
                                                                curRes, ds.room.id,
                                                                checkIn.toString(), checkOut.toString()
                                                            ) && !hasBlockConflict(
                                                                curBlks, ds.room.id,
                                                                checkIn.toString(), checkOut.toString()
                                                            )
                                                            if (noConflict) onCreateRequest(ds.room, checkIn, checkOut)
                                                        }
                                                    }
                                                }
                                                dragState = null
                                            },
                                            onDragCancel = { dragState = null }
                                        )
                                    }
                            ) {
                                // Background stripes
                                Row(Modifier.fillMaxWidth().height(rowH)) {
                                    days.forEach { day ->
                                        val isWeekend = day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY
                                        val isToday   = day == today
                                        val isHoliday = day in holidayMap
                                        val todayLineColor = MaterialTheme.colorScheme.primary
                                        Box(Modifier.width(DAY_W).fillMaxHeight()
                                            .background(when {
                                                isToday   -> MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                                isHoliday -> HOLIDAY_COLOR.copy(alpha = 0.35f)
                                                isWeekend -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                                else      -> Color.Transparent
                                            })
                                            .drawBehind {
                                                if (isToday) {
                                                    drawLine(todayLineColor, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 2f)
                                                    drawLine(todayLineColor, Offset(size.width, 0f), Offset(size.width, size.height), strokeWidth = 2f)
                                                } else {
                                                    drawLine(divColor, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
                                                }
                                            })
                                    }
                                }
                                // Column highlight overlay (hovered day, any row)
                                if (hoveredDayIdx != null) {
                                    Box(
                                        Modifier
                                            .offset(x = DAY_W * hoveredDayIdx!!)
                                            .width(DAY_W).height(rowH)
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
                                    )
                                }
                                // Row highlight overlay
                                if (hoveredRoomId == room.id) {
                                    Box(
                                        Modifier.fillMaxWidth().height(rowH)
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.05f))
                                    )
                                }
                                // Lane divider line when split
                                if (showCancelled && !isExpanded) {
                                    Box(Modifier.fillMaxWidth().height(1.dp).offset(y = LANE_H)
                                        .background(divColor.copy(alpha = 0.5f)))
                                }
                                // Room block bands
                                val roomBlocksInView = (blocksByRoom[room.id] ?: emptyList()).filter { block ->
                                    !LocalDate.parse(block.toDate).isBefore(dateStart) &&
                                    !LocalDate.parse(block.fromDate).isAfter(dateEnd)
                                }
                                roomBlocksInView.forEach { block ->
                                    val from = LocalDate.parse(block.fromDate)
                                    val to   = LocalDate.parse(block.toDate)
                                    val geo  = bandGeo(from, to) ?: return@forEach
                                    val bLeft      = geo[0] as Dp
                                    val bWidth     = geo[1] as Dp
                                    val leftRound  = geo[2] as Boolean
                                    val rightRound = geo[3] as Boolean
                                    val blockBandH = if (isExpanded) expandedBandH else BAND_H
                                    val bTop = if (showCancelled && !isExpanded)
                                        LANE_H + (LANE_H - blockBandH) / 2
                                    else
                                        (rowH - blockBandH) / 2
                                    Box(
                                        Modifier
                                            .offset(x = bLeft, y = bTop)
                                            .width(bWidth).height(blockBandH)
                                            .clip(RoundedCornerShape(
                                                topStart    = if (leftRound)  4.dp else 0.dp,
                                                bottomStart = if (leftRound)  4.dp else 0.dp,
                                                topEnd      = if (rightRound) 4.dp else 0.dp,
                                                bottomEnd   = if (rightRound) 4.dp else 0.dp
                                            ))
                                            .background(Color(0xFF607D8B))
                                            .clickable { onBlockClick(block) },
                                        contentAlignment = Alignment.CenterStart
                                    ) {
                                        Text(
                                            block.reason ?: s.blocked,
                                            modifier = Modifier.padding(horizontal = 4.dp),
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                // Cancelled/no-show bands — top lane when split, otherwise centered
                                cancelledRes.forEach { res ->
                                    val from = LocalDate.parse(res.checkInDate)
                                    val to   = LocalDate.parse(res.checkOutDate)
                                    val geo  = bandGeo(from, to) ?: return@forEach
                                    val bLeft      = geo[0] as Dp
                                    val bWidth     = geo[1] as Dp
                                    val leftRound  = geo[2] as Boolean
                                    val rightRound = geo[3] as Boolean
                                    val bandH      = BAND_H
                                    val bTop       = (LANE_H - bandH) / 2
                                    val (bg, fg)   = STATUS_PALETTE[res.status] ?: (Color(0xFFE0E0E0) to Color(0xFF424242))
                                    val dotColorC  = paymentDotColor(res.totalAmount, res.paidAmount, res.id in settledChannelResIds)
                                    val showDpC    = dpPending(res) && leftRound
                                    val hasNoteC   = res.description?.isNotBlank() == true
                                    val noteLabelC = res.description?.takeIf { it.isNotBlank() }?.replace("\n", "; ")
                                    Box(
                                        Modifier
                                            .offset(x = bLeft, y = bTop)
                                            .width(bWidth).height(bandH)
                                            .clip(RoundedCornerShape(
                                                topStart    = if (leftRound)  4.dp else 0.dp,
                                                bottomStart = if (leftRound)  4.dp else 0.dp,
                                                topEnd      = if (rightRound) 4.dp else 0.dp,
                                                bottomEnd   = if (rightRound) 4.dp else 0.dp
                                            ))
                                            .background(bg)
                                            .clickable { onEditRequest(res) }
                                    ) {
                                        if (showDpC) {
                                            Box(Modifier.align(Alignment.CenterStart).padding(start = 2.dp)
                                                .clip(RoundedCornerShape(2.dp)).background(Color(0xFFE65100))
                                                .padding(horizontal = 2.dp, vertical = 1.dp)) {
                                                Text("DP", style = MaterialTheme.typography.labelSmall.copy(fontSize = 7.sp), color = Color.White)
                                            }
                                        }
                                        val endPaddingC = when {
                                            dotColorC != null && hasNoteC && rightRound -> 21.dp
                                            dotColorC != null && rightRound             -> 12.dp
                                            hasNoteC && rightRound                      -> 12.dp
                                            else                                        -> 4.dp
                                        }
                                        Text(
                                            if (noteLabelC != null) "${res.guestName} · $noteLabelC" else res.guestName,
                                            modifier = Modifier.padding(start = if (showDpC) 18.dp else 4.dp,
                                                end = endPaddingC)
                                                .align(Alignment.CenterStart),
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                            color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                        if (rightRound) {
                                            if (hasNoteC) {
                                                Box(Modifier.align(Alignment.CenterEnd)
                                                    .padding(end = if (dotColorC != null) 12.dp else 3.dp)
                                                    .size(7.dp).clip(RoundedCornerShape(1.dp))
                                                    .background(fg.copy(alpha = 0.5f)))
                                            }
                                            if (dotColorC != null) {
                                                Box(Modifier.align(Alignment.CenterEnd).padding(end = 3.dp)
                                                    .size(6.dp).clip(CircleShape).background(dotColorC))
                                            }
                                        }
                                    }
                                }
                                // Active reservation bands — bottom lane when split, otherwise centered
                                activeRes.forEach { res ->
                                    val from = LocalDate.parse(res.checkInDate)
                                    val to   = LocalDate.parse(res.checkOutDate)
                                    val geo  = bandGeo(from, to) ?: return@forEach
                                    val bLeft      = geo[0] as Dp
                                    val bWidth     = geo[1] as Dp
                                    val leftRound  = geo[2] as Boolean
                                    val rightRound = geo[3] as Boolean
                                    val bandH      = if (isExpanded) expandedBandH else BAND_H
                                    val bTop = when {
                                        isExpanded                   -> (rowH - bandH) / 2
                                        showCancelled                -> LANE_H + (LANE_H - bandH) / 2
                                        else                         -> (rowH - bandH) / 2
                                    }
                                    val (bg, fg) = STATUS_PALETTE[res.status] ?: (Color(0xFFE0E0E0) to Color(0xFF424242))
                                    val dotColorA   = paymentDotColor(res.totalAmount, res.paidAmount, res.id in settledChannelResIds)
                                    val showDpA     = dpPending(res) && leftRound
                                    val hasNoteA    = res.description?.isNotBlank() == true
                                    val noteLabelA  = res.description?.takeIf { it.isNotBlank() }?.replace("\n", "; ")
                                    val isExternalA = res.source == "external"
                                    val nights = remember(res.checkInDate, res.checkOutDate) {
                                        runCatching {
                                            ChronoUnit.DAYS.between(
                                                LocalDate.parse(res.checkInDate),
                                                LocalDate.parse(res.checkOutDate)
                                            ).toInt()
                                        }.getOrDefault(0)
                                    }
                                    Box(
                                        Modifier
                                            .offset(x = bLeft, y = bTop)
                                            .width(bWidth).height(bandH)
                                            .clip(RoundedCornerShape(
                                                topStart    = if (leftRound)  4.dp else 0.dp,
                                                bottomStart = if (leftRound)  4.dp else 0.dp,
                                                topEnd      = if (rightRound) 4.dp else 0.dp,
                                                bottomEnd   = if (rightRound) 4.dp else 0.dp
                                            ))
                                            .background(bg)
                                            .clickable { onEditRequest(res) }
                                    ) {
                                        if (!isExpanded) {
                                            val leftBadgeWidth = when {
                                                showDpA && isExternalA && leftRound -> 34.dp
                                                showDpA && leftRound                -> 18.dp
                                                isExternalA && leftRound            -> 18.dp
                                                else                                -> 4.dp
                                            }
                                            if (showDpA && leftRound) {
                                                Box(Modifier.align(Alignment.CenterStart).padding(start = 2.dp)
                                                    .clip(RoundedCornerShape(2.dp)).background(Color(0xFFE65100))
                                                    .padding(horizontal = 2.dp, vertical = 1.dp)) {
                                                    Text("DP", style = MaterialTheme.typography.labelSmall.copy(fontSize = 7.sp), color = Color.White)
                                                }
                                            }
                                            if (isExternalA && leftRound) {
                                                Box(Modifier.align(Alignment.CenterStart)
                                                    .padding(start = if (showDpA) 20.dp else 2.dp)
                                                    .clip(RoundedCornerShape(2.dp))
                                                    .background(MaterialTheme.colorScheme.tertiary)
                                                    .padding(horizontal = 2.dp, vertical = 1.dp)) {
                                                    Text("B", style = MaterialTheme.typography.labelSmall.copy(fontSize = 7.sp),
                                                        color = MaterialTheme.colorScheme.onTertiary)
                                                }
                                            }
                                            val endPaddingA = when {
                                                dotColorA != null && hasNoteA && rightRound -> 21.dp
                                                dotColorA != null && rightRound             -> 12.dp
                                                hasNoteA && rightRound                      -> 12.dp
                                                else                                        -> 4.dp
                                            }
                                            Text(
                                                if (noteLabelA != null) "${res.guestName} · $noteLabelA" else res.guestName,
                                                modifier = Modifier.padding(start = leftBadgeWidth,
                                                    top = 4.dp,
                                                    end = endPaddingA),
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis
                                            )
                                            if (rightRound) {
                                                if (hasNoteA) {
                                                    Box(Modifier.align(Alignment.TopEnd)
                                                        .padding(top = 4.dp, end = if (dotColorA != null) 12.dp else 3.dp)
                                                        .size(7.dp).clip(RoundedCornerShape(1.dp))
                                                        .background(fg.copy(alpha = 0.5f)))
                                                }
                                                if (dotColorA != null) {
                                                    Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 3.dp)
                                                        .size(6.dp).clip(CircleShape).background(dotColorA))
                                                }
                                            }
                                        } else {
                                            Column(
                                                Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 5.dp),
                                                verticalArrangement = Arrangement.spacedBy(3.dp)
                                            ) {
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Box(
                                                        Modifier
                                                            .clip(RoundedCornerShape(3.dp))
                                                            .background(fg.copy(alpha = 0.2f))
                                                            .padding(horizontal = 4.dp, vertical = 1.dp)
                                                    ) {
                                                        Text(
                                                            s.statusName(res.status),
                                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                            color = fg
                                                        )
                                                    }
                                                    if (isExternalA) {
                                                        Box(
                                                            Modifier
                                                                .clip(RoundedCornerShape(3.dp))
                                                                .background(MaterialTheme.colorScheme.tertiary)
                                                                .padding(horizontal = 4.dp, vertical = 1.dp)
                                                        ) {
                                                            Text("Booking",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                                color = MaterialTheme.colorScheme.onTertiary)
                                                        }
                                                    }
                                                    Text(
                                                        res.guestName,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = fg, maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                    if (hasNoteA) {
                                                        Box(Modifier.size(7.dp).clip(RoundedCornerShape(1.dp))
                                                            .background(fg.copy(alpha = 0.5f)))
                                                    }
                                                    if (dotColorA != null) {
                                                        Box(Modifier.size(7.dp).clip(CircleShape).background(dotColorA))
                                                    }
                                                }
                                                // Check-in date + nights only
                                                Text(
                                                    "${res.checkInDate}  ($nights ${s.nightsAbbr})",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                    color = fg.copy(alpha = 0.85f),
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                                )
                                                val people = s.adultsStr(res.adults)
                                                val amountStr = res.totalAmount?.let { " · ${"%.0f".format(it)} PLN" } ?: ""
                                                Text(
                                                    "$people$amountStr",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                    color = fg.copy(alpha = 0.85f),
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                                )
                                                if (res.requiresDownPayment) {
                                                    Text(
                                                        "DP: ${res.downPaymentAmount?.let { "${"%.0f".format(it)} PLN" } ?: "required"}",
                                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                        color = Color(0xFFE65100),
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                if (noteLabelA != null) {
                                                    Text(
                                                        noteLabelA,
                                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                        color = fg.copy(alpha = 0.75f),
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                Spacer(Modifier.weight(1f))
                                                TextButton(
                                                    onClick = { onEditRequest(res) },
                                                    modifier = Modifier.height(22.dp),
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                                ) {
                                                    Text(s.edit, style = MaterialTheme.typography.labelSmall, color = fg)
                                                }
                                            }
                                        }
                                    }
                                }
                                // Drag preview band
                                if (dragState?.room?.id == room.id) {
                                    val ds    = dragState!!
                                    val s     = minOf(ds.startIdx, ds.endIdx)
                                    val e     = maxOf(ds.startIdx, ds.endIdx)
                                    val previewLeft  = if (halfShift) DAY_W * (s + 0.5f) + 1.dp else DAY_W * s + 1.dp
                                    val previewWidth = DAY_W * (e - s + 1) - 2.dp
                                    val bTop  = when {
                                        showCancelled && !isExpanded -> LANE_H + (LANE_H - BAND_H) / 2
                                        else -> (rowH - BAND_H) / 2
                                    }
                                    val cin  = days[s].toString()
                                    val cout = days[e].plusDays(1).toString()
                                    val hasResConflict   = hasReservationConflict(reservations, room.id, cin, cout)
                                    val hasBlkConflict   = hasBlockConflict(blocks, room.id, cin, cout)
                                    val isConflict = hasResConflict || hasBlkConflict
                                    val previewColor = when {
                                        isConflict              -> MaterialTheme.colorScheme.error
                                        dragMode == DragMode.Block    -> Color(0xFF607D8B)
                                        dragMode == DragMode.External -> MaterialTheme.colorScheme.tertiary
                                        else                    -> MaterialTheme.colorScheme.primary
                                    }
                                    Box(
                                        Modifier
                                            .offset(x = previewLeft, y = bTop)
                                            .width(previewWidth).height(BAND_H)
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(previewColor.copy(alpha = 0.3f))
                                            .border(1.dp, previewColor, RoundedCornerShape(4.dp))
                                    )
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                // Vertical scrollbar (right edge)
                AppVerticalScrollbar(
                    state    = vScroll,
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                )
                // Horizontal scrollbar (bottom edge)
                AppHorizontalScrollbar(
                    state    = hScroll,
                    modifier = Modifier.align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(end = 8.dp)
                )
            }
        }
    }
}


// ─── Searchable country dropdown ──────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CountryDropdownField(
    value: String,
    onValueChange: (String) -> Unit,
    options: List<String>,
    label: String,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val filtered = remember(value, options) {
        if (value.isBlank()) options
        else options.filter { it.contains(value, ignoreCase = true) }
    }
    ExposedDropdownMenuBox(expanded = expanded && filtered.isNotEmpty(), onExpandedChange = { expanded = it }, modifier = modifier) {
        OutlinedTextField(
            value = value,
            onValueChange = { onValueChange(it); expanded = true },
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryEditable).fillMaxWidth()
        )
        ExposedDropdownMenu(expanded = expanded && filtered.isNotEmpty(), onDismissRequest = { expanded = false }) {
            filtered.forEach { country ->
                DropdownMenuItem(text = { Text(country) }, onClick = { onValueChange(country); expanded = false })
            }
        }
    }
}

// ─── Guest input section (search existing or fill in new) ────────────────────

@Composable
private fun GuestInputSection(
    guests: List<GuestDto>,
    selectedGuest: GuestDto?,
    onSelectedGuestChange: (GuestDto?) -> Unit,
    firstName: String,    onFirstNameChange: (String) -> Unit,
    lastName: String,     onLastNameChange: (String) -> Unit,
    countryCode: String,  onCountryCodeChange: (String) -> Unit,
    phoneNumber: String,  onPhoneNumberChange: (String) -> Unit,
    country: String,      onCountryChange: (String) -> Unit,
    countryOptions: List<String>
) {
    val suggestions = remember(firstName, lastName, guests) {
        val fn = firstName.trim().lowercase()
        val ln = lastName.trim().lowercase()
        if (fn.isBlank() && ln.isBlank()) emptyList()
        else guests.filter { g ->
            (fn.isEmpty() || g.firstName.orEmpty().lowercase().contains(fn)) &&
            (ln.isEmpty() || g.lastName.lowercase().contains(ln))
        }.take(3)
    }

    val s = LocalStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (selectedGuest != null) {
            // Selected guest card
            val selectedInteraction = remember(selectedGuest.id) { MutableInteractionSource() }
            val selectedHovered by selectedInteraction.collectIsHoveredAsState()
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .hoverable(selectedInteraction)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                selectedGuest.fullName(),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            if (!selectedGuest.blacklisted && !selectedGuest.notes.isNullOrBlank()) {
                                Text(
                                    "note",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                                        .padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        val phone = formatPhone(selectedGuest.countryCode, selectedGuest.phoneNumber)
                        val detail = listOfNotNull(phone, selectedGuest.nationality).joinToString(" · ")
                        if (detail.isNotBlank()) Text(
                            detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    TextButton(
                        onClick = { onSelectedGuestChange(null) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(s.change, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
                if (selectedGuest.blacklisted) {
                    Text(
                        s.blacklistedWarning,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (selectedHovered && !selectedGuest.blacklisted && !selectedGuest.notes.isNullOrBlank()) {
                    Text(
                        selectedGuest.notes!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                    )
                }
            }
        } else {
            // Input fields
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(firstName, onFirstNameChange, label = { Text(s.firstNameLabel) }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(lastName,  onLastNameChange,  label = { Text(s.lastNameLabel) },  singleLine = true, modifier = Modifier.weight(1f))
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = countryCode, onValueChange = onCountryCodeChange,
                    label = { Text(s.codeLabel) },
                    placeholder = { Text("48") },
                    prefix = { Text("+") },
                    singleLine = true,
                    modifier = Modifier.width(90.dp)
                )
                OutlinedTextField(phoneNumber, onPhoneNumberChange, label = { Text(s.phoneNumberLabel) }, singleLine = true, modifier = Modifier.weight(1f))
            }
            CountryDropdownField(
                value = country, onValueChange = onCountryChange,
                options = countryOptions, label = s.countryLabel,
                modifier = Modifier.fillMaxWidth()
            )
            // Suggestions
            if (suggestions.isNotEmpty()) {
                Text(
                    s.didYouMean,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                suggestions.forEach { guest ->
                    val interactionSource = remember { MutableInteractionSource() }
                    val isHovered by interactionSource.collectIsHoveredAsState()
                    val cardBg = if (guest.blacklisted) MaterialTheme.colorScheme.errorContainer
                                 else MaterialTheme.colorScheme.surface
                    val cardBorder = if (guest.blacklisted) MaterialTheme.colorScheme.error
                                     else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(cardBg)
                            .border(1.dp, cardBorder, RoundedCornerShape(6.dp))
                            .hoverable(interactionSource)
                            .clickable { onSelectedGuestChange(guest) }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        guest.fullName(),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (guest.blacklisted) MaterialTheme.colorScheme.onErrorContainer
                                                else MaterialTheme.colorScheme.onSurface
                                    )
                                    if (!guest.blacklisted && !guest.notes.isNullOrBlank()) {
                                        Text(
                                            "note",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(MaterialTheme.colorScheme.tertiaryContainer)
                                                .padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                                val gPhone = formatPhone(guest.countryCode, guest.phoneNumber)
                                val detail = listOfNotNull(gPhone, guest.nationality).joinToString(" · ")
                                if (detail.isNotBlank()) Text(
                                    detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (guest.blacklisted) MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.7f)
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(s.select, style = MaterialTheme.typography.labelSmall,
                                color = if (guest.blacklisted) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.primary)
                        }
                        if (isHovered && !guest.blacklisted && !guest.notes.isNullOrBlank()) {
                            Text(
                                guest.notes!!,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// ─── Block Room dialog ────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BlockRoomDialog(
    rooms: List<RoomDto>,
    reservations: List<ReservationDto>,
    isSubmitting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (List<CreateRoomBlockRequest>) -> Unit
) {
    var selectedRoom  by remember { mutableStateOf(rooms.firstOrNull()) }
    var roomExpanded  by remember { mutableStateOf(false) }
    var blockAllRooms by remember { mutableStateOf(false) }
    var fromDate      by remember { mutableStateOf("") }
    var toDate        by remember { mutableStateOf("") }
    var reason        by remember { mutableStateOf("") }
    var showRangePicker by remember { mutableStateOf(false) }
    val s = LocalStrings.current

    val conflictsByRoom = remember(blockAllRooms, selectedRoom, fromDate, toDate, reservations) {
        val cin  = runCatching { LocalDate.parse(fromDate.trim()) }.getOrNull() ?: return@remember emptyList()
        val cout = runCatching { LocalDate.parse(toDate.trim()) }.getOrNull()  ?: return@remember emptyList()
        if (!cout.isAfter(cin)) return@remember emptyList()
        val toCheck = if (blockAllRooms) rooms else listOfNotNull(selectedRoom)
        toCheck.mapNotNull { room ->
            val matches = conflictingReservations(reservations, room.id, fromDate, toDate)
            if (matches.isEmpty()) null else room to matches
        }
    }
    val hasConflict = conflictsByRoom.isNotEmpty()
    val datesOk     = fromDate.isNotBlank() && toDate.isNotBlank()
    val roomOk      = blockAllRooms || selectedRoom != null
    val valid       = roomOk && datesOk && !hasConflict && !isSubmitting

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.blockRoomTitle) },
        text = {
            val blockScrollState = rememberScrollState()
            Box {
            Column(Modifier.fillMaxWidth().verticalScroll(blockScrollState).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // All-rooms checkbox
                Row(
                    Modifier.fillMaxWidth().clickable { blockAllRooms = !blockAllRooms },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(checked = blockAllRooms, onCheckedChange = { blockAllRooms = it })
                    Text(s.blockAllRoomsLabel, style = MaterialTheme.typography.bodyMedium)
                }
                // Room picker — disabled when blocking all
                ExposedDropdownMenuBox(
                    expanded = roomExpanded && !blockAllRooms,
                    onExpandedChange = { if (!blockAllRooms) roomExpanded = it }
                ) {
                    OutlinedTextField(
                        value = when {
                            blockAllRooms -> s.allRoomsLabel
                            else -> selectedRoom?.let { "${s.roomLabel(it.number)} · ${it.typeName}" } ?: s.selectRoomHint
                        },
                        onValueChange = {}, readOnly = true, label = { Text(s.roomFieldLabel) },
                        trailingIcon  = { if (!blockAllRooms) ExposedDropdownMenuDefaults.TrailingIcon(roomExpanded) },
                        enabled  = !blockAllRooms,
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                        singleLine = true
                    )
                    ExposedDropdownMenu(expanded = roomExpanded && !blockAllRooms, onDismissRequest = { roomExpanded = false }) {
                        rooms.forEach { room ->
                            DropdownMenuItem(
                                text  = { Text("${s.roomLabel(room.number)} · ${room.typeName}") },
                                onClick = { selectedRoom = room; roomExpanded = false }
                            )
                        }
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = fromDate,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(s.fromLabel) },
                        trailingIcon = {
                            TextButton(onClick = { showRangePicker = true },
                                contentPadding = PaddingValues(horizontal = 4.dp)) { Text("📅") }
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = toDate,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(s.toLabel) },
                        trailingIcon = {
                            TextButton(onClick = { showRangePicker = true },
                                contentPadding = PaddingValues(horizontal = 4.dp)) { Text("📅") }
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                }
                OutlinedTextField(
                    reason, { reason = it },
                    label       = { Text(s.reasonLabel) },
                    placeholder = { Text(s.reasonPlaceholder) },
                    singleLine  = true,
                    modifier    = Modifier.fillMaxWidth()
                )
                if (hasConflict) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("⚠", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        Text(
                            s.blockReservationConflict(conflictsByRoom.joinToString("; ") { (room, matches) ->
                                "${s.roomAbbr} ${room.number}: ${formatReservationConflictDetails(matches, s.locale)}"
                            }),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
            AppVerticalScrollbar(
                state    = blockScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val toBlock = if (blockAllRooms) rooms else listOfNotNull(selectedRoom)
                    onConfirm(toBlock.map { room ->
                        CreateRoomBlockRequest(
                            roomId   = room.id,
                            fromDate = fromDate.trim(),
                            toDate   = toDate.trim(),
                            reason   = reason.trim().ifBlank { null }
                        )
                    })
                },
                enabled = valid
            ) { Text(s.blockBtn) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } }
    )

    if (showRangePicker) {
        AppRangePickerDialog(
            startDate = fromDate,
            endDate   = toDate,
            onDismiss = { showRangePicker = false },
            onConfirm = { start, end -> fromDate = start; toDate = end; showRangePicker = false }
        )
    }
}

// ─── Block delete dialog ──────────────────────────────────────────────────────

@Composable
private fun EditGuestDialog(
    guest: GuestDto,
    onDismiss: () -> Unit,
    onConfirm: (UpdateGuestRequest) -> Unit
) {
    val s = LocalStrings.current
    var firstName   by remember(guest.id) { mutableStateOf(guest.firstName ?: "") }
    var lastName    by remember(guest.id) { mutableStateOf(guest.lastName) }
    var countryCode by remember(guest.id) { mutableStateOf(guest.countryCode ?: "") }
    var phoneNumber by remember(guest.id) { mutableStateOf(guest.phoneNumber ?: "") }
    var nationality by remember(guest.id) { mutableStateOf(guest.nationality ?: "") }
    var blacklisted by remember(guest.id) { mutableStateOf(guest.blacklisted) }
    var notes       by remember(guest.id) { mutableStateOf(guest.notes ?: "") }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(guest.fullName()) },
        text = {
            val guestScrollState = rememberScrollState()
            Box {
            Column(
                Modifier.fillMaxWidth().verticalScroll(guestScrollState).padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(firstName, { firstName = it }, label = { Text(s.firstNameLabel) }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(lastName,  { lastName  = it }, label = { Text(s.lastNameLabel) },  singleLine = true, modifier = Modifier.weight(1f))
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = countryCode, onValueChange = { countryCode = it },
                        label = { Text(s.codeLabel) }, prefix = { Text("+") },
                        singleLine = true, modifier = Modifier.width(90.dp)
                    )
                    OutlinedTextField(phoneNumber, { phoneNumber = it }, label = { Text(s.phoneNumberLabel) }, singleLine = true, modifier = Modifier.weight(1f))
                }
                CountryDropdownField(
                    value = nationality, onValueChange = { nationality = it },
                    options = s.countryNames, label = s.countryLabel,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Checkbox(checked = blacklisted, onCheckedChange = { blacklisted = it })
                    Text(s.blacklistedLabel, style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text(s.guestNotesLabel) },
                    placeholder = { Text(s.guestNotesPlaceholder) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
                    maxLines = 5
                )
            }
            AppVerticalScrollbar(
                state    = guestScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = {
                        onConfirm(UpdateGuestRequest(
                            firstName   = firstName.trim().ifBlank { null },
                            lastName    = lastName.trim(),
                            countryCode = countryCode.trim().ifBlank { null },
                            phoneNumber = phoneNumber.trim().ifBlank { null },
                            nationality = nationality.trim().ifBlank { null },
                            blacklisted = blacklisted,
                            notes       = notes.trim().ifBlank { null }
                        ))
                    },
                    enabled = lastName.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(s.saveGuestBtn) }
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(s.cancel) }
            }
        }
    )
}

@Composable
private fun RoomBlockDeleteDialog(
    block: RoomBlockDto,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val s = LocalStrings.current
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.removeBlockTitle) },
        text  = { Text(s.removeBlockConfirm(block.roomNumber, block.fromDate, block.toDate, block.reason)) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors  = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) { Text(s.remove) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } }
    )
}

// ─── Date range picker fields ──────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ResDateRangePickerFields(
    checkInLabel: String, checkIn: String, onCheckInChange: (String) -> Unit,
    checkOutLabel: String, checkOut: String, onCheckOutChange: (String) -> Unit
) {
    var showPicker by remember { mutableStateOf(false) }
    val s = LocalStrings.current

    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = checkIn, onValueChange = {}, readOnly = true,
            label = { Text(checkInLabel) },
            trailingIcon = {
                TextButton(onClick = { showPicker = true },
                    contentPadding = PaddingValues(horizontal = 4.dp)) { Text("📅") }
            },
            modifier = Modifier.weight(1f), singleLine = true
        )
        OutlinedTextField(
            value = checkOut, onValueChange = {}, readOnly = true,
            label = { Text(checkOutLabel) },
            trailingIcon = {
                TextButton(onClick = { showPicker = true },
                    contentPadding = PaddingValues(horizontal = 4.dp)) { Text("📅") }
            },
            modifier = Modifier.weight(1f), singleLine = true
        )
    }

    if (showPicker) {
        AppRangePickerDialog(
            startDate = checkIn,
            endDate   = checkOut,
            onDismiss = { showPicker = false },
            onConfirm = { start, end -> onCheckInChange(start); onCheckOutChange(end); showPicker = false }
        )
    }
}
