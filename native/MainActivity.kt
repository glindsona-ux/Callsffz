package __PACOTE__

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.getcapacitor.BridgeActivity
import com.getcapacitor.WebViewListener

class MainActivity : BridgeActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(ScreenSharePlugin::class.java)   // plugin de tela + serviço da call (nativo)
        registerPlugin(HavenNotifyPlugin::class.java)   // notificações do Haven (nativo)
        registerPlugin(HavenAtividadePlugin::class.java) // atividade: jogo aberto / música tocando (nativo)
        super.onCreate(savedInstanceState)
        protegerMotorDoWebView()
        if (savedInstanceState == null) mostrarComoFechou()   // DIAGNÓSTICO TEMPORÁRIO: diz por que o Android fechou o app da última vez
        abrirLink(intent)
        abrirNotificacao(intent, frio = true)
        // Android 13+: sem essa permissão a notificação "Você está em call" não aparece
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7001)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        abrirLink(intent)
        abrirNotificacao(intent, frio = false)
    }

    /** Em segundo plano o WebView (a call) não pode ser pausado. */
    override fun onStart() { super.onStart(); HavenNotifyPlugin.emPrimeiroPlano = true }
    override fun onPause() { super.onPause(); manterWebView() }
    override fun onStop() { super.onStop(); HavenNotifyPlugin.emPrimeiroPlano = false; manterWebView() }

    /**
     * A call roda DENTRO do WebView. O "motor" dele (renderer) é um processo à parte e, por padrão, perde a
     * prioridade quando o app sai da tela: o Android mata esse motor e o app inteiro fecha/reinicia (a call cai).
     * 1) prioridade ALTA mesmo sem estar visível; 2) se o motor morrer mesmo assim, o app NÃO fecha: recria a tela.
     */
    private fun protegerMotorDoWebView() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                bridge?.webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        } catch (e: Throwable) {}
        try {
            bridge?.addWebViewListener(object : WebViewListener() {
                override fun onRenderProcessGone(webView: WebView, detail: RenderProcessGoneDetail): Boolean {
                    runOnUiThread { try { recreate() } catch (e: Throwable) {} }
                    return true
                }
            })
        } catch (e: Throwable) {}
    }

    /**
     * DIAGNÓSTICO TEMPORÁRIO (tirar depois de achar o problema). Android 11+ guarda o motivo real da morte do app.
     * Se o app fechou sozinho nos últimos 30 min (não foi você que fechou), mostra uma caixa com o motivo.
     */
    private fun mostrarComoFechou() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val lista = am.getHistoricalProcessExitReasons(packageName, 0, 3)
            val agora = System.currentTimeMillis()
            val sb = StringBuilder()
            for (e in lista) {
                if (agora - e.timestamp > 30 * 60 * 1000L) continue
                if (e.reason == ApplicationExitInfo.REASON_USER_REQUESTED || e.reason == ApplicationExitInfo.REASON_EXIT_SELF) continue
                val motivo = when (e.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "CRASH (erro no app)"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH NATIVO"
                    ApplicationExitInfo.REASON_ANR -> "ANR (app travou)"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "POUCA MEMÓRIA"
                    ApplicationExitInfo.REASON_SIGNALED -> "MORTO PELO SISTEMA (sinal)"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "USO EXCESSIVO DE RECURSOS"
                    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDÊNCIA MORREU"
                    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "MUDANÇA DE PERMISSÃO"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "FALHA AO INICIAR"
                    ApplicationExitInfo.REASON_OTHER -> "OUTRO"
                    else -> "DESCONHECIDO (${e.reason})"
                }
                val seg = (agora - e.timestamp) / 1000
                sb.append("• ").append(motivo).append(" — há ").append(seg).append("s\n")
                sb.append("  importância: ").append(e.importance).append("\n")
                val d = e.description
                if (!d.isNullOrEmpty()) sb.append("  ").append(d).append("\n")
                sb.append("\n")
            }
            if (sb.isEmpty()) return
            AlertDialog.Builder(this)
                .setTitle("Por que o app fechou")
                .setMessage(sb.toString().trim())
                .setPositiveButton("OK", null)
                .show()
        } catch (e: Throwable) {}
    }

    private fun manterWebView() {
        try { bridge?.webView?.let { it.onResume(); it.resumeTimers() } } catch (e: Throwable) {}
    }

    override fun onDestroy() {
        if (isFinishing) {   // fechou o app de vez: encerra o serviço da call (o push continua funcionando)
            try { stopService(Intent(this, CallService::class.java)) } catch (e: Throwable) {}
            try { stopService(Intent(this, NotifService::class.java)) } catch (e: Throwable) {}
        }
        super.onDestroy()
    }

    /** Link https://SEU-SITE/call/sala/... (vindo do Discord) abre direto a sala dentro do app. */
    private fun abrirLink(i: Intent?) {
        val u: Uri = i?.data ?: return
        val base = Uri.parse(bridge.config.serverUrl ?: return)
        if (u.scheme == "https" && u.host == base.host && (u.path ?: "").startsWith("/call/")) {
            bridge.webView.post { bridge.webView.loadUrl(u.toString()) }
        }
    }

    /**
     * Toque numa notificação do Haven: abre o canal (e a mensagem). Com o app fechado, o site ainda não carregou:
     * guarda em `pendente` e o site pega em estado(). Com o app já aberto, avisa o site na hora.
     */
    private fun abrirNotificacao(i: Intent?, frio: Boolean) {
        val c = i?.getStringExtra(HavenNotifyPlugin.EXTRA_C) ?: return
        if (c.isEmpty()) return
        val s = i.getStringExtra(HavenNotifyPlugin.EXTRA_S) ?: ""
        val m = i.getStringExtra(HavenNotifyPlugin.EXTRA_M) ?: "0"
        i.removeExtra(HavenNotifyPlugin.EXTRA_C)           // não repete ao girar a tela / voltar
        HavenNotifyPlugin.limpar(this, c)
        if (frio) { HavenNotifyPlugin.pendente = Triple(s, c, m); return }
        val js = "window.dispatchEvent(new CustomEvent('havenAbrirNotif',{detail:{s:${org.json.JSONObject.quote(s)},c:${org.json.JSONObject.quote(c)},m:${org.json.JSONObject.quote(m)}}}))"
        bridge?.webView?.post { try { bridge.webView.evaluateJavascript(js, null) } catch (e: Throwable) {} }
    }
}
