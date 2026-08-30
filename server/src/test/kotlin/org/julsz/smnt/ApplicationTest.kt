package org.julsz.smnt

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import org.junit.Before
import kotlin.test.*

class ApplicationTest {

    @Before
    fun setup() {
        TestDb.init()
        TestDb.reset()
    }

    @Test
    fun `root endpoint is unauthenticated and returns no content with no framework fingerprint`() = testApplication {
        application {
            configureApp()
        }
        val response = client.get("/")
        assertEquals(HttpStatusCode.NoContent, response.status)
        assertTrue(response.bodyAsText().isBlank())
    }
}