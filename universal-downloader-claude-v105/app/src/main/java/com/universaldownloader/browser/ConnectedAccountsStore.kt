package com.universaldownloader.browser

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.universaldownloader.core.model.Platform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Persistência local do estado de conexão das contas.
 *
 * ESCOLHA DE ARMAZENAMENTO: DataStore Preferences (androidx.datastore:datastore-preferences:1.1.1).
 * Motivo: é o armazenamento recomendado pelo Android para pares chave/valor pequenos,
 * assíncrono (Flow), sem bloqueio da thread principal — ao contrário do SharedPreferences
 * clássico, cujo `commit()`/`apply()` e leitura síncrona são propensos a ANR em telas de
 * lista. EncryptedSharedPreferences foi considerado e descartado: o que guardamos aqui
 * não é segredo (apenas um booleano + timestamp + nome de exibição opcional), então
 * criptografia adicionaria dependência (security-crypto) sem benefício real.
 *
 * O QUE É GUARDADO (por plataforma): apenas
 *  - `connected: Boolean` — se o usuário concluiu o login na página oficial;
 *  - `connectedAt: Long` — quando (epoch millis), só para exibição;
 *  - `displayName: String?` — nome de exibição opcional, digitado/informado pelo
 *    usuário ou deixado em branco (nunca extraído de cookies ou da página).
 *
 * O QUE NUNCA É GUARDADO: senhas, tokens, cookies, sessões ou qualquer credencial.
 * O login acontece somente na WebView, na página oficial da plataforma, e a sessão
 * vive apenas no CookieManager do sistema WebView — este store guarda só o fato de
 * que o usuário disse que conectou.
 *
 * LIMITAÇÃO CONHECIDA: este store registra o estado *declarado* pelo usuário (ele
 * toca em "Já fiz login" no navegador). Não há como o app confirmar, sem ler cookies
 * ou injetar JavaScript, se a sessão realmente existe — e ler cookies/injetar JS é
 * proibido pelo spec de segurança do app. Consequência: o estado pode ficar
 * desatualizado (ex.: sessão expirada na plataforma, mas o app ainda mostra
 * "Conectada"). O extrator continua sendo a autoridade: ele valida o acesso a cada
 * download e devolve `needsLogin = true` quando o conteúdo exige login, mesmo com a
 * conta marcada como conectada.
 */
private val Context.connectedAccountsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "connected_accounts"
)

class ConnectedAccountsStore(private val context: Context) {

    private val dataStore: DataStore<Preferences> =
        context.applicationContext.connectedAccountsDataStore

    private fun connectedKey(platform: Platform) =
        booleanPreferencesKey("connected_${platform.name}")

    private fun connectedAtKey(platform: Platform) =
        longPreferencesKey("connected_at_${platform.name}")

    private fun displayNameKey(platform: Platform) =
        stringPreferencesKey("display_name_${platform.name}")

    /**
     * Marca a plataforma como conectada. Chamado somente depois que o usuário
     * conclui o login na página oficial dentro da WebView e toca em "Já fiz login".
     * Não recebe — nem guarda — nenhuma credencial.
     */
    suspend fun markConnected(platform: Platform, displayName: String? = null) {
        dataStore.edit { prefs ->
            prefs[connectedKey(platform)] = true
            prefs[connectedAtKey(platform)] = System.currentTimeMillis()
            if (displayName.isNullOrBlank()) {
                prefs.remove(displayNameKey(platform))
            } else {
                prefs[displayNameKey(platform)] = displayName.trim()
            }
        }
    }

    /** Remove o registro local de conexão da plataforma. Não toca em credenciais (não há nenhuma guardada). */
    suspend fun disconnect(platform: Platform) {
        dataStore.edit { prefs ->
            prefs[connectedKey(platform)] = false
            prefs.remove(connectedAtKey(platform))
            prefs.remove(displayNameKey(platform))
        }
    }

    /** Observa se a plataforma está marcada como conectada. */
    fun isConnected(platform: Platform): Flow<Boolean> =
        dataStore.data.map { prefs -> prefs[connectedKey(platform)] ?: false }

    /** Observa quando a plataforma foi conectada (epoch millis), ou null se nunca conectou. */
    fun connectedAt(platform: Platform): Flow<Long?> =
        dataStore.data.map { prefs -> prefs[connectedAtKey(platform)] }

    /** Observa o nome de exibição opcional guardado para a plataforma. */
    fun displayName(platform: Platform): Flow<String?> =
        dataStore.data.map { prefs -> prefs[displayNameKey(platform)] }

    /** Observa a lista de plataformas atualmente marcadas como conectadas. */
    fun connectedPlatforms(): Flow<List<Platform>> =
        dataStore.data.map { prefs ->
            Platform.entries.filter { platform ->
                CONNECTABLE_PLATFORMS.contains(platform) &&
                    (prefs[connectedKey(platform)] ?: false)
            }
        }

    companion object {
        /** Plataformas que aceitam conexão via login no navegador. DIRECT e UNKNOWN não são contas. */
        val CONNECTABLE_PLATFORMS: List<Platform> = listOf(
            Platform.YOUTUBE,
            Platform.INSTAGRAM,
            Platform.TIKTOK,
            Platform.FACEBOOK,
            Platform.X,
            Platform.VIMEO
        )
    }
}
