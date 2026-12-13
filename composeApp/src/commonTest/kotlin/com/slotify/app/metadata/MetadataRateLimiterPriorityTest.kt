package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class MetadataRateLimiterPriorityTest {

    @Test
    fun backgroundWaitsWhileUserRequestPending() = runBlocking {
        // interval 0 → only priority contention, no artificial spacing.
        val limiter = MetadataRateLimiter(intervalMs = 0)
        val order = mutableListOf<String>()

        withContext(Dispatchers.Default) {
            val background = async {
                limiter.execute(MetadataPriority.Background) {
                    order += "bg-start"
                    delay(200)
                    order += "bg-end"
                }
            }
            // Let background grab the mutex first.
            delay(30)
            val user = async {
                limiter.execute(MetadataPriority.User) {
                    order += "user"
                }
            }
            // Queue another background while user is waiting — must not run
            // until user finishes (userPending > 0).
            delay(10)
            val lateBackground = async {
                limiter.execute(MetadataPriority.Background) {
                    order += "late-bg"
                }
            }
            background.await()
            user.await()
            lateBackground.await()
        }

        val userIdx = order.indexOf("user")
        val lateBgIdx = order.indexOf("late-bg")
        assertTrue(userIdx >= 0, "user request ran: $order")
        assertTrue(lateBgIdx >= 0, "late background ran: $order")
        assertTrue(
            lateBgIdx > userIdx,
            "background must wait for user lane ($order)",
        )
        // First background may interleave before user (already held mutex).
        assertEquals(listOf("bg-start", "bg-end", "user", "late-bg"), order)
    }

    @Test
    fun userDoesNotQueueBehindLaterBackgroundSpacingOnly() = runBlocking {
        val limiter = MetadataRateLimiter(intervalMs = 0)
        val order = mutableListOf<String>()
        withContext(Dispatchers.Default) {
            // No in-flight work — user should run immediately.
            limiter.execute(MetadataPriority.User) { order += "user" }
            limiter.execute(MetadataPriority.Background) { order += "bg" }
        }
        assertEquals(listOf("user", "bg"), order)
    }
}
