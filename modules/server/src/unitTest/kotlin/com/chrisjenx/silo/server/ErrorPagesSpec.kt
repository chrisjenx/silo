/*
 * Copyright 2026 Silo contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.chrisjenx.silo.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ClosedByteChannelException
import org.slf4j.LoggerFactory

private const val KEY = "8bfc7bfea7fa63a9933effede02cf373946648a01c1235e0b533d14a12c16dd5"

class ErrorPagesSpec : BehaviorSpec({

    given("the silo error handler") {
        `when`("a handler fails because the client closed the connection") {
            then("nothing is logged above DEBUG") {
                val events =
                    captureErrorLogs {
                        throw ClosedByteChannelException(java.io.IOException("Broken pipe"))
                    }
                events.filter { it.level.isGreaterOrEqual(Level.INFO) }.shouldBeEmpty()
            }
        }

        `when`("the call is cancelled because the client hung up before the response") {
            then("nothing is logged above DEBUG") {
                val events =
                    captureErrorLogs {
                        throw java.util.concurrent.CancellationException("client disconnected")
                    }
                events.filter { it.level.isGreaterOrEqual(Level.INFO) }.shouldBeEmpty()
            }
        }

        `when`("a handler on /cache/{key} fails unexpectedly") {
            then("it responds 500 and logs ERROR with only the 12-char key prefix") {
                val events = captureErrorLogs(expectStatus = HttpStatusCode.InternalServerError) { error("boom") }
                events shouldHaveSize 1
                events.single().level shouldBe Level.ERROR
                events.single().formattedMessage shouldContain KEY.take(12)
                events.single().formattedMessage shouldNotContain KEY
            }
        }
    }
})

private fun captureErrorLogs(
    expectStatus: HttpStatusCode? = null,
    fail: () -> Unit,
): List<ILoggingEvent> {
    val logger = LoggerFactory.getLogger(ERRORS_LOGGER) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    val previous = logger.level
    logger.level = Level.DEBUG
    logger.addAppender(appender)
    try {
        testApplication {
            application {
                install(StatusPages) { siloExceptionHandling() }
                routing { get("/cache/{key}") { fail() } }
            }
            val response = client.get("/cache/$KEY")
            if (expectStatus != null) response.status shouldBe expectStatus
        }
    } finally {
        logger.detachAppender(appender)
        logger.level = previous
    }
    return appender.list.toList()
}
