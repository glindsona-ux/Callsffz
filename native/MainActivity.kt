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
        if (savedInstanceState == null) mostrarComoFechou()   // DIAGNÓSTICO TEMPORÁRIO: diz por que o app fechou da última vez
        marcar("onCreate (" + (if (savedInstanceState == null) "do zero" else "recriada") + ")")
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
    override fun onStart() {
        super.onStart(); HavenNotifyPlugin.emPrimeiroPlano = true; marcar("onStart (voltou pra tela)")
        try { runOnUiThread { bridge?.webView?.evaluateJavascript("window._ffzNativo=0", null) } } catch (e: Throwable) {}   // voltou: o site pode reassumir a call
        mostrarDiagDoServico()
    }
    override fun onPause() { super.onPause(); manterWebView() }
    override fun onUserLeaveHint() { super.onUserLeaveHint(); passarCallParaServico() }   // apertou Início/recentes: o mais cedo possível
    override fun onStop() { super.onStop(); HavenNotifyPlugin.emPrimeiroPlano = false; manterWebView(); marcar("onStop (saiu da tela)"); passarCallParaServico() }

    /**
     * Estando numa call, entrega a call ao serviço nativo (processo separado) pra ela sobreviver ao app ser minimizado/removido.
     * O serviço entra na sala com a mesma identidade, o que expulsa a conexão do site; por isso avisamos o site antes (flag),
     * pra ele não tentar reconectar e brigar pela conexão.
     */
    private fun passarCallParaServico() {
        try {
            if (!VozReserva.pronta()) return
            runOnUiThread { try { bridge?.webView?.evaluateJavascript("window._ffzNativo=1", null) } catch (e: Throwable) {} }
            val i = Intent(this, CallService::class.java).setAction(CallService.ASSUMIR)
                .putExtra("url", VozReserva.url).putExtra("token", VozReserva.token).putExtra("mic", VozReserva.mic)
            try { startService(i) } catch (e: Throwable) { ContextCompat.startForegroundService(this, i) }
            marcar("call passada pro serviço (mic=" + VozReserva.mic + ")")
        } catch (e: Throwable) { marcar("falha ao passar call pro serviço: " + e.javaClass.simpleName) }
    }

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
                    marcar("motor do WebView morreu (crash=" + (if (Build.VERSION.SDK_INT >= 26) detail.didCrash() else "?") + ") -> recriando a tela")
                    runOnUiThread { try { recreate() } catch (e: Throwable) {} }
                    return true
                }
            })
        } catch (e: Throwable) {}
    }

    /**
     * DIAGNÓSTICO TEMPORÁRIO (tirar depois de achar o problema).
     * Mostra (1) por que o Android encerrou o processo da última vez (sem filtro) e (2) os últimos eventos da tela
     * (saiu da tela, quem chamou finish(), onDestroy...), pra descobrir quem derrubou o app.
     */
    private fun marcar(txt: String) {
        try {
            val sp = getSharedPreferences("haven_diag", Context.MODE_PRIVATE)
            val hora = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            val l = (sp.getString("ev", "") ?: "").split("\n").filter { it.isNotEmpty() }.takeLast(14).toMutableList()
            l.add("$hora $txt")
            sp.edit().putString("ev", l.joinToString("\n")).commit()
        } catch (e: Throwable) {}
    }

    /** DIAGNÓSTICO TEMPORÁRIO: o que o serviço nativo da call fez enquanto o app estava minimizado. */
    private fun mostrarDiagDoServico() {
        try {
            val f = java.io.File(filesDir, "call_diag.txt")
            if (!f.exists()) return
            val txt = f.readLines().takeLast(14).joinToString("\n")
            f.delete()
            if (txt.isBlank()) return
            AlertDialog.Builder(this).setTitle("Serviço da call (diagnóstico)").setMessage(txt).setPositiveButton("OK", null).show()
        } catch (e: Throwable) {}
    }

    private fun mostrarComoFechou() {
        try {
            val sb = StringBuilder()
            if (Build.VERSION.SDK_INT >= 30) {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val agora = System.currentTimeMillis()
                for (e in am.getHistoricalProcessExitReasons(packageName, 0, 4)) {
                    val d = e.description ?: ""
                    if (agora - e.timestamp > 15 * 60 * 1000L) continue
                    if (d.contains("installPackage") || d.contains("isolated not needed")) continue
                    val motivo = when (e.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "CRASH (erro no app)"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH NATIVO"
                        ApplicationExitInfo.REASON_ANR -> "ANR (app travou)"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "POUCA MEMÓRIA"
                        ApplicationExitInfo.REASON_SIGNALED -> "MORTO PELO SISTEMA (sinal)"
                        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "USO EXCESSIVO DE RECURSOS"
                        ApplicationExitInfo.REASON_USER_REQUESTED -> "PEDIDO DO USUÁRIO / TAREFA REMOVIDA"
                        ApplicationExitInfo.REASON_EXIT_SELF -> "O PRÓPRIO APP SE ENCERROU"
                        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDÊNCIA MORREU"
                        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "MUDANÇA DE PERMISSÃO"
                        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "FALHA AO INICIAR"
                        ApplicationExitInfo.REASON_OTHER -> "OUTRO"
                        else -> "DESCONHECIDO (${e.reason})"
                    }
                    sb.append("• ").append(motivo).append(" — há ").append((agora - e.timestamp) / 1000).append("s (importância ").append(e.importance).append(")\n")
                    if (d.isNotEmpty()) sb.append("  ").append(d).append("\n")
                }
            }
            val ev = getSharedPreferences("haven_diag", Context.MODE_PRIVATE).getString("ev", "") ?: ""
            if (ev.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append("Últimos eventos:\n").append(ev)
            }
            getSharedPreferences("haven_diag", Context.MODE_PRIVATE).edit().remove("ev").commit()
            if (sb.isEmpty()) return
            AlertDialog.Builder(this)
                .setTitle("Por que o app fechou")
                .setMessage(sb.toString().trim())
                .setPositiveButton("OK", null)
                .show()
        } catch (e: Throwable) {}
    }

    override fun finish() {
        marcar("finish() chamado por: " + Throwable().stackTrace.drop(1).take(6).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName })
        super.finish()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        marcar("memória apertada, nível $level")
    }

    private fun manterWebView() {
        try { bridge?.webView?.let { it.onResume(); it.resumeTimers() } } catch (e: Throwable) {}
    }

    override fun onDestroy() {
        marcar("onDestroy finishing=$isFinishing config=$isChangingConfigurations")
        if (isFinishing) {   // fechou o app de vez: encerra o serviço da call (o push continua funcionando)
            // CallService NÃO é encerrado aqui: se ele estiver segurando a call, ela continua (notificação "Sair da call")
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
