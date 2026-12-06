package com.universaldownloader.browser

import android.app.Application
import android.webkit.CookieManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.universaldownloader.core.model.Platform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Estado de uma plataforma na tela de contas. */
data class AccountUiState(
    val platform: Platform,
    val connected: Boolean,
    val connectedAt: Long?
)

/**
 * ViewModel da tela "Contas conectadas". A UI só fala com ele — nunca com o
 * [ConnectedAccountsStore] ou com o [CookieManager] diretamente.
 *
 * DESCONECTAR — o que acontece de fato:
 *  1. O registro local é apagado no [ConnectedAccountsStore] (a plataforma volta
 *     a aparecer como "Não conectada").
 *  2. Os cookies de sessão do WebView são limpos com
 *     `CookieManager.removeSessionCookies()` + `flush()`.
 *
 * LIMITAÇÃO DOCUMENTADA: o Android NÃO oferece API pública para apagar cookies
 * de um único domínio. As opções do CookieManager são:
 *  - `removeSessionCookies()` — apaga só cookies de sessão (é o que usamos);
 *  - `removeAllCookies()` — apaga TODOS os cookies de TODAS as plataformas.
 * Por isso, "Desconectar" aqui limpa o estado local + os cookies de sessão, mas
 * cookies persistentes daquele domínio podem sobreviver no WebView do sistema
 * até expirarem. Na prática, a maioria dos logins usa cookie de sessão, então o
 * logout costuma valer; mas não é garantido a 100%. Por segurança, NÃO usamos
 * `removeAllCookies()` aqui: ele desconectaria as outras plataformas sem o
 * usuário pedir. Se o usuário quiser garantia total, ele pode limpar os dados
 * do app nas configurações do Android.
 */
class AccountsViewModel(application: Application) : AndroidViewModel(application) {

    private val store = ConnectedAccountsStore(application.applicationContext)

    /** Lista de todas as plataformas conectáveis com seu estado atual. */
    val accounts: StateFlow<List<AccountUiState>> =
        combine(
            ConnectedAccountsStore.CONNECTABLE_PLATFORMS.map { platform ->
                combine(
                    store.isConnected(platform),
                    store.connectedAt(platform)
                ) { connected, connectedAt ->
                    AccountUiState(platform, connected, connectedAt)
                }
            }
        ) { states -> states.toList() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Plataformas atualmente conectadas (para a HomeScreen / extrator consultarem). */
    val connectedPlatforms: Flow<List<Platform>> = store.connectedPlatforms()

    fun isConnected(platform: Platform): Flow<Boolean> = store.isConnected(platform)

    /** Marca a plataforma como conectada, após o login concluído na WebView. */
    fun markConnected(platform: Platform, displayName: String? = null) {
        viewModelScope.launch { store.markConnected(platform, displayName) }
    }

    /** Desconecta: apaga o estado local e limpa os cookies de sessão do WebView. */
    fun disconnect(platform: Platform) {
        viewModelScope.launch {
            store.disconnect(platform)
            CookieManager.getInstance().removeSessionCookies(null)
            CookieManager.getInstance().flush()
        }
    }

    class Factory(private val application: Application) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(AccountsViewModel::class.java)) {
                return AccountsViewModel(application) as T
            }
            throw IllegalArgumentException("ViewModel desconhecido: ${modelClass.name}")
        }
    }
}
