package org.julsz.smnt.routes

import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.insert
import org.julsz.smnt.CreateHotelRequest
import org.julsz.smnt.HotelDto
import org.julsz.smnt.auth.AuthPrincipal
import org.julsz.smnt.auth.hotelIdsFor
import org.julsz.smnt.auth.requireAdmin
import org.julsz.smnt.db.Hotels

fun Route.hotelRoutes() {
    get("/hotels") {
        val principal = call.principal<AuthPrincipal>()
            ?: return@get call.respond(HttpStatusCode.Unauthorized)
        // Non-admins only see hotels they hold a role in; a global admin sees all.
        val scope = if (principal.appRole == "admin") null else hotelIdsFor(principal.userId)
        call.respond(queryHotels(scope))
    }

    post("/hotels") {
        if (!call.requireAdmin()) return@post
        val req = call.receive<CreateHotelRequest>()
        call.respond(HttpStatusCode.Created, createHotel(req))
    }
}

private fun queryHotels(scope: List<Int>? = null): List<HotelDto> = transaction {
    val rows = if (scope == null) Hotels.selectAll()
               else Hotels.selectAll().where { Hotels.id inList scope }
    rows.map {
        HotelDto(
            id      = it[Hotels.id],
            name    = it[Hotels.name],
            address = it[Hotels.address],
            phone   = it[Hotels.phone],
            email   = it[Hotels.email]
        )
    }
}

private fun createHotel(req: CreateHotelRequest): HotelDto = transaction {
    val newId = Hotels.insert {
        it[Hotels.name]    = req.name
        it[Hotels.address] = req.address
        it[Hotels.phone]   = req.phone
        it[Hotels.email]   = req.email
    } get Hotels.id
    HotelDto(id = newId, name = req.name, address = req.address,
             phone = req.phone, email = req.email)
}
