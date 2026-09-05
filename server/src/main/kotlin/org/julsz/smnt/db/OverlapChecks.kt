package org.julsz.smnt.db

import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.LocalDate

private val NON_BLOCKING_STATUSES = setOf("cancelled", "no_show")

/**
 * Human-readable description of the reservation(s) that would collide with [from, to) for
 * `roomId`, e.g. "Guest A (2026-01-05 -> 2026-01-08), Guest B (2026-01-07 -> 2026-01-10)".
 * Null if there is no overlap.
 */
fun reservationOverlapDetails(roomId: Int, from: String, to: String, excludeId: Int? = null): String? =
    transaction {
        val cin = LocalDate.parse(from)
        val cout = LocalDate.parse(to)
        var query = Reservations.selectAll().where {
            (Reservations.roomId eq roomId) and
            (Reservations.checkInDate less cout) and
            (Reservations.checkOutDate greater cin)
        }
        if (excludeId != null) query = query.andWhere { Reservations.id neq excludeId }
        val rows = query.filter { it[Reservations.status] !in NON_BLOCKING_STATUSES }
        if (rows.isEmpty()) return@transaction null

        val guestIds = rows.map { it[Reservations.guestId] }.toSet()
        val guestNames = Guests.selectAll().where { Guests.id inList guestIds }
            .associate { it[Guests.id] to listOfNotNull(it[Guests.firstName], it[Guests.lastName]).joinToString(" ") }

        rows.joinToString(", ") { r ->
            val name = guestNames[r[Reservations.guestId]] ?: "?"
            "$name (${r[Reservations.checkInDate]} -> ${r[Reservations.checkOutDate]})"
        }
    }

/**
 * Human-readable description of the room block(s) that would collide with [from, to) for
 * `roomId`. Null if there is no overlap.
 */
fun blockOverlapDetails(roomId: Int, from: String, to: String): String? =
    transaction {
        val fromDate = LocalDate.parse(from)
        val toDate = LocalDate.parse(to)
        val rows = RoomBlocks.selectAll().where {
            (RoomBlocks.roomId eq roomId) and
            (RoomBlocks.fromDate less toDate) and
            (RoomBlocks.toDate greater fromDate)
        }.toList()
        if (rows.isEmpty()) return@transaction null

        rows.joinToString(", ") { b ->
            val reason = b[RoomBlocks.reason]?.takeIf { it.isNotBlank() }
            val range = "${b[RoomBlocks.fromDate]} -> ${b[RoomBlocks.toDate]}"
            if (reason != null) "$range ($reason)" else range
        }
    }
