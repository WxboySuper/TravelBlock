package com.travelblock.app.data.todoist

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import java.net.URLEncoder

interface TodoistRepository {
    val isConnected: Flow<Boolean>
    suspend fun connect(token: String): TodoistResult<Unit>
    suspend fun disconnect()
    suspend fun loadTasks(forceRefresh: Boolean = false): TodoistResult<List<TodoistTask>>
    suspend fun completeTask(id: String): TodoistResult<Unit>
}

class DefaultTodoistRepository(
    private val tokenStore: TodoistTokenStore,
    private val http: TodoistHttpClient,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val cacheTtlMillis: Long = DEFAULT_CACHE_TTL_MILLIS,
) : TodoistRepository {
    override val isConnected: Flow<Boolean> = tokenStore.token.map { !it.isNullOrBlank() }
    @Volatile private var cachedTasks: List<TodoistTask> = emptyList()
    @Volatile private var cachedAtMillis: Long? = null
    private val completedTaskIds = mutableSetOf<String>()

    override suspend fun connect(token: String): TodoistResult<Unit> {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) return TodoistResult.Failure("Paste your Todoist token to connect.")
        return try {
            val response = http.request(TodoistHttpRequest("tasks?limit=1", cleanToken, "GET"))
            if (response.code !in 200..299) return TodoistResult.Failure(mapTodoistStatus(response.code))
            TodoistParser.parseTasks(response.body)
            tokenStore.save(cleanToken)
            cachedAtMillis = null
            cachedTasks = emptyList()
            completedTaskIds.clear()
            TodoistResult.Success(Unit)
        } catch (error: Exception) {
            TodoistResult.Failure(mapTodoistFailure(error))
        }
    }

    override suspend fun disconnect() {
        tokenStore.clear()
        cachedAtMillis = null
        cachedTasks = emptyList()
        completedTaskIds.clear()
    }

    override suspend fun loadTasks(forceRefresh: Boolean): TodoistResult<List<TodoistTask>> {
        val token = tokenStore.token.first()
            ?: return TodoistResult.Failure("Connect Todoist in Settings.")
        if (shouldUseFreshCache(forceRefresh)) {
            return TodoistResult.Success(cachedTasks)
        }
        return try {
            fetchAndCacheTasks(token)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (cachedTasks.isNotEmpty()) TodoistResult.Success(cachedTasks)
            else TodoistResult.Failure(mapTodoistFailure(error))
        }
    }

    private fun shouldUseFreshCache(forceRefresh: Boolean): Boolean {
        if (forceRefresh) return false
        val cachedAt = cachedAtMillis ?: return false
        return nowMillis() - cachedAt in 0 until cacheTtlMillis
    }

    private suspend fun fetchAndCacheTasks(token: String): TodoistResult<List<TodoistTask>> {
        val (projectsResponse, allResponse, dueResponse) = fetchTaskResponses(token)
        val result = parseTaskResponses(projectsResponse, allResponse, dueResponse)
        if (result is TodoistResult.Success) {
            cachedTasks = result.value
            cachedAtMillis = nowMillis()
        }
        return result
    }

    private suspend fun fetchTaskResponses(
        token: String,
    ): Triple<TodoistHttpResponse, TodoistHttpResponse, TodoistHttpResponse> {
        val duePath = taskFilterPath("today | overdue")
        return coroutineScope {
            val projectsDeferred = async { http.request(TodoistHttpRequest("projects", token, "GET")) }
            val allDeferred = async { http.request(TodoistHttpRequest("tasks?limit=50", token, "GET")) }
            val dueDeferred = async { http.request(TodoistHttpRequest(duePath, token, "GET")) }
            Triple(projectsDeferred.await(), allDeferred.await(), dueDeferred.await())
        }
    }

    private fun parseTaskResponses(
        projectsResponse: TodoistHttpResponse,
        allResponse: TodoistHttpResponse,
        dueResponse: TodoistHttpResponse,
    ): TodoistResult<List<TodoistTask>> {
        val failedResponse = listOf(projectsResponse, allResponse, dueResponse)
            .firstOrNull { it.code !in 200..299 }
        if (failedResponse != null) {
            return TodoistResult.Failure(mapTodoistStatus(failedResponse.code))
        }
        val projects = TodoistParser.parseProjects(projectsResponse.body)
        val all = TodoistParser.parseTasks(allResponse.body, projects).tasks
        val dueIds = TodoistParser.parseTasks(dueResponse.body, projects).tasks.map { it.id }.toSet()
        val sorted = all.distinctBy { it.id }.sortedWith(
            compareByDescending<TodoistTask> { it.id in dueIds }.thenBy { it.content.lowercase() },
        ).take(MAX_TASKS)
        return TodoistResult.Success(sorted)
    }

    override suspend fun completeTask(id: String): TodoistResult<Unit> {
        if (id in completedTaskIds) return TodoistResult.Success(Unit)
        val token = tokenStore.token.first()
            ?: return TodoistResult.Failure("Connect Todoist in Settings.")
        return try {
            val encodedId = URLEncoder.encode(id, Charsets.UTF_8.name())
            val response = http.request(TodoistHttpRequest("tasks/$encodedId/close", token, "POST"))
            if (response.code == 204 || response.code in 200..299) {
                completedTaskIds += id
                cachedAtMillis = null
                TodoistResult.Success(Unit)
            }
            else TodoistResult.Failure(mapTodoistStatus(response.code))
        } catch (error: Exception) {
            TodoistResult.Failure(mapTodoistFailure(error))
        }
    }

    companion object {
        private const val MAX_TASKS = 50
        const val DEFAULT_CACHE_TTL_MILLIS = 30_000L
    }
}
