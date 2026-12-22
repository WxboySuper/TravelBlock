package com.travelblock.app.data.todoist

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultTodoistRepositoryTest {
    @Test fun connectsOnlyAfterValidationAndUsesV1CloseEndpoint() = runTest {
        val store = FakeTokenStore()
        val http = FakeHttp(
            listOf(
                TodoistHttpResponse(200, """{"results":[],"next_cursor":null}"""),
                TodoistHttpResponse(204, ""),
            ),
        )
        val repository = DefaultTodoistRepository(store, http)
        assertTrue(repository.connect("secret-test-value") is TodoistResult.Success)
        assertEquals("secret-test-value", store.value.value)
        assertTrue(repository.completeTask("abc") is TodoistResult.Success)
        assertTrue(repository.completeTask("abc") is TodoistResult.Success)
        assertEquals("tasks?limit=1", http.calls[0].first)
        assertEquals(2, http.calls.size)
        assertEquals("tasks/abc/close", http.calls[1].first)
        assertEquals("POST", http.calls[1].third)
    }

    @Test fun unauthorizedValidationDoesNotPersistToken() = runTest {
        val store = FakeTokenStore()
        val repository = DefaultTodoistRepository(store, FakeHttp(listOf(TodoistHttpResponse(401, ""))))
        val result = repository.connect("invalid")
        assertEquals("token invalid", (result as TodoistResult.Failure).message)
        assertEquals(null, store.value.value)
    }

    @Test fun loadTasksRunsRequestsConcurrentlyAndPreservesDueFirstSorting() = runTest {
        val store = FakeTokenStore("valid-token")
        val http = PathRoutedFakeHttp(delayMillis = 100L)
        val repository = DefaultTodoistRepository(store, http, nowMillis = { currentTime })

        val startTime = currentTime
        val result = repository.loadTasks()
        val elapsed = currentTime - startTime

        assertEquals(100L, elapsed)
        assertEquals(3, http.calls.size)
        assertEquals(
            setOf("projects", "tasks?limit=50", taskFilterPath("today | overdue")),
            http.calls.map { it.path }.toSet(),
        )
        val tasks = (result as TodoistResult.Success).value
        assertEquals(listOf("2", "3", "1"), tasks.map { it.id })
        assertEquals("Work", tasks.first { it.id == "2" }.projectName)
        assertEquals("Personal", tasks.first { it.id == "1" }.projectName)
    }

    @Test fun loadTasksMapsNonSuccessStatusCode() = runTest {
        val store = FakeTokenStore("valid-token")
        val http = PathRoutedFakeHttp(dueResponse = TodoistHttpResponse(429, ""))
        val repository = DefaultTodoistRepository(store, http)

        val result = repository.loadTasks()

        assertEquals("rate limited, try later", (result as TodoistResult.Failure).message)
    }

    @Test fun loadTasksReturnsFreshCacheUntilTtlExpires() = runTest {
        val store = FakeTokenStore("valid-token")
        var now = 1_000L
        val http = PathRoutedFakeHttp()
        val repository = DefaultTodoistRepository(
            tokenStore = store,
            http = http,
            nowMillis = { now },
            cacheTtlMillis = 30_000L,
        )

        val first = repository.loadTasks() as TodoistResult.Success
        assertEquals(3, http.calls.size)

        now += 29_999L
        val cached = repository.loadTasks() as TodoistResult.Success
        assertEquals(first.value, cached.value)
        assertEquals(3, http.calls.size)

        now += 1L
        val refreshed = repository.loadTasks() as TodoistResult.Success
        assertEquals(first.value, refreshed.value)
        assertEquals(6, http.calls.size)
    }

    @Test fun loadTasksForceRefreshBypassesFreshCache() = runTest {
        val store = FakeTokenStore("valid-token")
        val http = PathRoutedFakeHttp()
        val repository = DefaultTodoistRepository(
            tokenStore = store,
            http = http,
            nowMillis = { 1_000L },
            cacheTtlMillis = 30_000L,
        )

        repository.loadTasks()
        assertEquals(3, http.calls.size)

        repository.loadTasks(forceRefresh = true)
        assertEquals(6, http.calls.size)
    }

    @Test fun connectDisconnectAndCompleteTaskInvalidateCache() = runTest {
        val store = FakeTokenStore("token-1")
        val http = PathRoutedFakeHttp()
        val repository = DefaultTodoistRepository(
            tokenStore = store,
            http = http,
            nowMillis = { 1_000L },
            cacheTtlMillis = 30_000L,
        )

        repository.loadTasks()
        assertEquals(3, http.calls.size)

        assertTrue(repository.completeTask("2") is TodoistResult.Success)
        repository.loadTasks()
        assertEquals(7, http.calls.size)

        assertTrue(repository.connect("token-2") is TodoistResult.Success)
        repository.loadTasks()
        assertEquals(11, http.calls.size)

        repository.disconnect()
        store.save("token-3")
        repository.loadTasks()
        assertEquals(14, http.calls.size)
    }

    @Test fun expiredCacheFallsBackToStaleTasksOnIoException() = runTest {
        val store = FakeTokenStore("valid-token")
        var now = 1_000L
        val http = PathRoutedFakeHttp()
        val repository = DefaultTodoistRepository(
            tokenStore = store,
            http = http,
            nowMillis = { now },
            cacheTtlMillis = 10_000L,
        )

        val initial = repository.loadTasks() as TodoistResult.Success
        now += 15_000L
        http.failureToThrow = IOException("network down")

        val fallback = repository.loadTasks() as TodoistResult.Success
        assertEquals(initial.value, fallback.value)
    }

    @Test fun loadTasksRethrowsCancellationExceptionInsteadOfReturningStaleCache() = runTest {
        val store = FakeTokenStore("valid-token")
        var now = 1_000L
        val http = PathRoutedFakeHttp()
        val repository = DefaultTodoistRepository(
            tokenStore = store,
            http = http,
            nowMillis = { now },
            cacheTtlMillis = 10_000L,
        )

        assertTrue(repository.loadTasks() is TodoistResult.Success)

        now += 15_000L
        http.delayMillis = 500L
        val deferred = async { repository.loadTasks() }
        advanceTimeBy(100L)
        runCurrent()
        deferred.cancel()

        try {
            deferred.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected: cancelled coroutine must not swallow cancellation or return stale cache.
        }
    }

    private class FakeTokenStore(initial: String? = null) : TodoistTokenStore {
        val value = MutableStateFlow(initial)
        override val token: Flow<String?> = value
        override suspend fun save(token: String) { value.value = token }
        override suspend fun clear() { value.value = null }
    }

    private class FakeHttp(responses: List<TodoistHttpResponse>) : TodoistHttpClient {
        private val pending = responses.toMutableList()
        val calls = mutableListOf<Triple<String, String, String>>()
        override suspend fun request(request: TodoistHttpRequest): TodoistHttpResponse {
            calls += Triple(request.path, request.token, request.method)
            return pending.removeAt(0)
        }
    }

    private class PathRoutedFakeHttp(
        var delayMillis: Long = 0L,
        var failureToThrow: Throwable? = null,
        private val projectsResponse: TodoistHttpResponse = TodoistHttpResponse(
            200,
            """{"results":[{"id":"p1","name":"Work"},{"id":"p2","name":"Personal"}]}""",
        ),
        private val allTasksResponse: TodoistHttpResponse = TodoistHttpResponse(
            200,
            """{"results":[
                {"id":"1","content":"Beta task","project_id":"p2","priority":1},
                {"id":"2","content":"Zeta due task","project_id":"p1","due":{"string":"today"},"priority":2},
                {"id":"3","content":"Alpha task","project_id":"p1","priority":1},
                {"id":"2","content":"Zeta due task","project_id":"p1","due":{"string":"today"},"priority":2}
            ],"next_cursor":null}""",
        ),
        private val dueResponse: TodoistHttpResponse = TodoistHttpResponse(
            200,
            """{"results":[{"id":"2","content":"Zeta due task","project_id":"p1","due":{"string":"today"},"priority":2}],"next_cursor":null}""",
        ),
    ) : TodoistHttpClient {
        val calls = mutableListOf<TodoistHttpRequest>()

        override suspend fun request(request: TodoistHttpRequest): TodoistHttpResponse {
            calls += request
            if (delayMillis > 0L) delay(delayMillis)
            failureToThrow?.let { throw it }
            return when {
                request.path == "projects" -> projectsResponse
                request.path == "tasks?limit=50" -> allTasksResponse
                request.path == taskFilterPath("today | overdue") -> dueResponse
                request.path == "tasks?limit=1" -> TodoistHttpResponse(200, """{"results":[],"next_cursor":null}""")
                request.path.endsWith("/close") -> TodoistHttpResponse(204, "")
                else -> error("Unexpected path: ${request.path}")
            }
        }
    }
}
