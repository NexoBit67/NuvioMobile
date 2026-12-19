package com.nuvio.app.features.tmdb

import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.SupabaseProvider
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.functions.functions
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable

@Serializable
internal data class TmdbProxyRequest(
    val path: String,
    val query: Map<String, String>,
)

internal suspend fun fetchTmdbText(endpoint: String, query: Map<String, String>): String {
    check(ServerConfigurationRepository.active.value.backendUrl.startsWith("https://", ignoreCase = true)) {
        "TMDB requires an HTTPS backend"
    }
    val client = SupabaseProvider.client
    check(!client.auth.currentSessionOrNull()?.accessToken.isNullOrBlank()) { "Sign in to use TMDB" }
    val payload = TmdbProxyRequest(endpoint.removePrefix("/"), query.filterValues { it.isNotBlank() })
    val response = client.functions.invoke("tmdb-proxy", payload)
    check(response.status.isSuccess()) { "TMDB request failed (${response.status.value})" }
    return response.bodyAsText()
}
