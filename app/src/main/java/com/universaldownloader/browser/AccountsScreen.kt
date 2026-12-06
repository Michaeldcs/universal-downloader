package com.universaldownloader.browser

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.universaldownloader.core.model.Platform
import com.universaldownloader.ui.glass.GlassIconButton
import com.universaldownloader.ui.glass.GlassOutlineButton
import com.universaldownloader.ui.glass.GlassSurface
import com.universaldownloader.ui.glass.PillButton
import com.universaldownloader.ui.theme.SuccessSoft
import com.universaldownloader.ui.theme.TextPrimary
import com.universaldownloader.ui.theme.TextSecondary
import java.text.DateFormat
import java.util.Date

/**
 * Páginas OFICIAIS de login de cada plataforma. O navegador abre exatamente
 * essas URLs — nunca uma página intermediária do app. O usuário digita a senha
 * somente lá, na página da própria plataforma.
 */
object PlatformLogin {
    fun loginUrl(platform: Platform): String = when (platform) {
        Platform.YOUTUBE -> "https://accounts.google.com/ServiceLogin?service=youtube&continue=https://www.youtube.com/"
        Platform.INSTAGRAM -> "https://www.instagram.com/accounts/login/"
        Platform.TIKTOK -> "https://www.tiktok.com/login"
        Platform.FACEBOOK -> "https://www.facebook.com/login"
        Platform.X -> "https://x.com/i/flow/login"
        Platform.VIMEO -> "https://vimeo.com/log_in"
        Platform.PINTEREST -> "https://www.pinterest.com/login/"
        Platform.DIRECT, Platform.UNKNOWN -> "https://www.google.com"
    }

    /** Domínios da plataforma (referência para a UI e para documentar o escopo da desconexão). */
    fun domains(platform: Platform): List<String> = when (platform) {
        Platform.YOUTUBE -> listOf("youtube.com", "accounts.google.com")
        Platform.INSTAGRAM -> listOf("instagram.com")
        Platform.TIKTOK -> listOf("tiktok.com")
        Platform.FACEBOOK -> listOf("facebook.com")
        Platform.X -> listOf("x.com", "twitter.com")
        Platform.VIMEO -> listOf("vimeo.com")
        Platform.PINTEREST -> listOf("pinterest.com")
        Platform.DIRECT, Platform.UNKNOWN -> emptyList()
    }
}

/**
 * Tela "Contas conectadas".
 *
 * Esta é a tela de destino do fluxo de login exigido: quando o usuário tenta
 * baixar um conteúdo que exige login, a HomeScreen mostra
 * "Este conteúdo pode exigir que você conecte sua conta para continuar." com o
 * botão "Conectar conta" — esse botão deve navegar para cá.
 *
 * Fluxo:
 *  - "Conectar" -> [onOpenBrowser] com a plataforma e a URL oficial de login;
 *    o [BrowserScreen] abre e, ao fim do login, o usuário toca em "Já fiz login".
 *  - "Desconectar" -> apaga o estado local e limpa os cookies de sessão
 *    (ver limitação documentada em [AccountsViewModel]).
 *
 * Visual Liquid Glass: linhas de conta em vidro, botão Conectar em pílula
 * branca, Desconectar em pílula de vidro com borda.
 *
 * @param onOpenBrowser chamado com (plataforma, url de login) — o chamador
 *   (NavHost) abre o [BrowserScreen] com esses parâmetros.
 * @param onBack volta para a tela anterior.
 */
@Composable
fun AccountsScreen(
    onOpenBrowser: (Platform, String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AccountsViewModel = run {
        val app = LocalContext.current.applicationContext as Application
        viewModel(factory = AccountsViewModel.Factory(app))
    }
) {
    val accounts by viewModel.accounts.collectAsState()

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassIconButton(
                icon = Icons.Default.ArrowBack,
                contentDescription = "Voltar",
                onClick = onBack
            )
            Text(
                text = "Contas conectadas",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary,
                modifier = Modifier.padding(start = 8.dp)
            )
        }

        Text(
            text = "Conecte sua conta para baixar conteúdos que exigem login. " +
                "O login é feito na página oficial da plataforma, dentro do app — " +
                "o app nunca pede sua senha e nunca guarda senhas, tokens ou cookies.",
            color = TextSecondary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = "Estar conectado não garante que o download vai funcionar: " +
                "o aplicativo sempre verifica se o conteúdo permite o download.",
            color = TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 8.dp)
        ) {
            items(accounts, key = { it.platform.name }) { account ->
                AccountRow(
                    account = account,
                    onConnect = { onOpenBrowser(account.platform, PlatformLogin.loginUrl(account.platform)) },
                    onDisconnect = { viewModel.disconnect(account.platform) }
                )
            }
        }
    }
}

@Composable
private fun AccountRow(
    account: AccountUiState,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit
) {
    GlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        frosted = false,
        tint = Color.White.copy(alpha = 0.06f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Ícone genérico de conta (o app não usa logos das plataformas).
            GlassSurface(
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                frosted = false,
                tint = Color.White.copy(alpha = 0.10f)
            ) {
                Icon(
                    Icons.Default.AccountCircle,
                    contentDescription = null,
                    modifier = Modifier
                        .size(48.dp)
                        .padding(4.dp),
                    tint = Color.White.copy(alpha = 0.85f)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = account.platform.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                if (account.connected) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = SuccessSoft
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Conectada",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextPrimary
                        )
                    }
                    account.connectedAt?.let { at ->
                        Text(
                            text = "desde " + DateFormat.getDateInstance().format(Date(at)),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                } else {
                    Text(
                        text = "Não conectada",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            if (account.connected) {
                GlassOutlineButton(text = "Desconectar", onClick = onDisconnect)
            } else {
                PillButton(text = "Conectar", onClick = onConnect, small = true)
            }
        }
    }
}
