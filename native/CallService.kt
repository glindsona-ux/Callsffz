package __PACOTE__

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Segura a call quando o app vai pro segundo plano (igual ao Discord).
 * Roda num PROCESSO SEPARADO (":call"): se o Android/Vivo remover a tela do app e matar o processo principal, este continua.
 *
 * Dois papéis:
 *  1) "guardião": serviço em primeiro plano (microfone) + trava de CPU/Wi-Fi, ligado ao entrar na call.
 *  2) "assumir": ao minimizar, o app manda url+token e este serviço ENTRA NA CALL como você (mesma identidade), liga o microfone e
 *     toca o áudio dos outros. O servidor expulsa a conexão antiga do site (identidade duplicada), então não há eco/duplicidade.
 *     Ao voltar pro app, o site entra de novo e expulsa esta conexão: o serviço volta a ser só guardião.
 * Só áudio: vídeo, tela compartilhada, volume por pessoa e "desativar áudio" não existem enquanto minimizado.
 */
class CallService : Service() {
    companion object {
        const val ASSUMIR = "haven.call.ASSUMIR"
        const val SAIR = "haven.call.SAIR"
        const val MUDO = "haven.call.MUDO"
        private const val CANAL = "ffz_call"
        private const val ID = 1201
    }

    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var sala: Room? = null
    private var conectando = false
    private var encerrando = false
    private var primeiroPlano = false
    private var micLigado = false
    private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    /** DIAGNÓSTICO TEMPORÁRIO: o app principal mostra estas linhas ao voltar pra tela (arquivo, porque é outro processo). */
    private fun diag(txt: String) {
        try {
            val hora = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            java.io.File(filesDir, "call_diag.txt").appendText("$hora $txt\n")
        } catch (e: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == SAIR) { encerrar(); return START_NOT_STICKY }
        if (intent?.action == MUDO) { alternarMic(); return START_NOT_STICKY }
        if (!primeiroPlano) {   // só na 1ª vez (chamar de novo com o app em segundo plano pode ser barrado pelo Android 14)
            try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notificacao(false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                else startForeground(ID, notificacao(false))
                primeiroPlano = true
            } catch (e: Throwable) {
                stopSelf()
                return START_NOT_STICKY
            }
            travar()
        }
        if (intent?.action == ASSUMIR) {
            assumir(intent.getStringExtra("url") ?: "", intent.getStringExtra("token") ?: "", intent.getBooleanExtra("mic", false))
        }
        return START_NOT_STICKY
    }

    private fun notificacao(nativo: Boolean): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CANAL, "Call em andamento", NotificationManager.IMPORTANCE_LOW))
        }
        val abrir = packageManager.getLaunchIntentForPackage(packageName)
        val pi = if (abrir != null) PendingIntent.getActivity(this, 0, abrir, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) else null
        val b = NotificationCompat.Builder(this, CANAL)
            .setContentTitle("HAVEN")
            .setContentText(if (nativo) (if (micLigado) "Em call (segundo plano) · microfone ligado" else "Em call (segundo plano) · microfone mudo") else "Você está em call. Toque para voltar.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
        if (nativo) {
            val sair = PendingIntent.getService(this, 1, Intent(this, CallService::class.java).setAction(SAIR), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val mudo = PendingIntent.getService(this, 2, Intent(this, CallService::class.java).setAction(MUDO), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(android.R.drawable.ic_btn_speak_now, if (micLigado) "Mutar" else "Desmutar", mudo)
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Sair da call", sair)
        }
        return b.build()
    }

    private fun atualizarNotificacao(nativo: Boolean) {
        try { getSystemService(NotificationManager::class.java).notify(ID, notificacao(nativo)) } catch (e: Throwable) {}
    }

    /** Entra na call como você e segura o áudio. Se já estiver conectado/conectando, não faz nada. */
    private fun assumir(url: String, token: String, mic: Boolean) {
        if (url.isEmpty() || token.isEmpty() || sala != null || conectando || encerrando) return
        conectando = true
        escopo.launch {
            var minha: Room? = null
            try {
                val nova: Room = withContext(Dispatchers.Default) { LiveKit.create(applicationContext) }   // pesado (WebRTC): fora da thread principal
                minha = nova
                sala = nova
                escopo.launch {   // se a conexão acabar (expulsa porque o site voltou, ou caiu de vez), volta a ser só guardião
                    nova.events.collect { ev -> if (ev is RoomEvent.Disconnected && sala === nova) aoDesconectar() }
                }
                diag("assumir: recebi token, mic pedido=$mic")
                withTimeout(20000) { nova.connect(url, token) }
                diag("conectou na sala (outros na sala: " + nova.remoteParticipants.size + ")")
                micLigado = false
                if (mic) {
                    delay(1200)   // dá tempo do site soltar o microfone (ele é expulso quando entramos) antes de pegarmos
                    withTimeout(10000) { nova.localParticipant.setMicrophoneEnabled(true) }
                    micLigado = true
                    diag("microfone ligado")
                } else diag("microfone ficou MUDO (você estava mutado ao minimizar)")
                try { val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager; diag("áudio: modo=" + am.mode + " alto-falante=" + am.isSpeakerphoneOn) } catch (e: Throwable) {}
                atualizarNotificacao(true)
            } catch (e: Throwable) {
                diag("FALHA ao assumir: " + e.javaClass.simpleName + " " + (e.message ?: ""))
                try { sala = null; withContext(Dispatchers.Default) { minha?.disconnect() } } catch (e2: Throwable) {}
                atualizarNotificacao(false)
            } finally {
                conectando = false
            }
        }
    }

    /** Botão "Mutar/Desmutar" da notificação. */
    private fun alternarMic() {
        val r = sala ?: return
        escopo.launch {
            try {
                val novo = !micLigado
                withTimeout(10000) { r.localParticipant.setMicrophoneEnabled(novo) }
                micLigado = novo
                diag(if (novo) "microfone ligado (botão)" else "microfone mutado (botão)")
            } catch (e: Throwable) { diag("falha ao mutar/desmutar: " + e.javaClass.simpleName) }
            atualizarNotificacao(true)
        }
    }

    private fun aoDesconectar() {
        diag("desconectado da sala (voltou pro app, ou caiu)")
        if (encerrando) return
        sala = null
        atualizarNotificacao(false)
    }

    /** "Sair da call" da notificação: desconecta, tira a notificação e encerra o serviço. */
    private fun encerrar() {
        encerrando = true
        val r = sala
        sala = null
        escopo.launch {
            try { withContext(Dispatchers.Default) { r?.disconnect() } } catch (e: Throwable) {}
            try { stopForeground(true) } catch (e: Throwable) {}
            stopSelf()
        }
    }

    @Suppress("DEPRECATION")
    private fun travar() {
        try {
            if (cpu == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ffzcall:cpu").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)   // solta sozinho em 6h por segurança
                }
            }
        } catch (e: Throwable) {}
        try {
            if (wifi == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ffzcall:wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Throwable) {}
    }

    private fun soltar() {
        try { if (cpu?.isHeld == true) cpu?.release() } catch (e: Throwable) {}
        try { if (wifi?.isHeld == true) wifi?.release() } catch (e: Throwable) {}
        cpu = null
        wifi = null
    }

    // Arrastar o app da lista de recentes NÃO encerra mais o serviço: se ele estiver segurando a call, a call continua
    // (a notificação tem "Sair da call"). Quem encerra: sair da call no site, ou o botão da notificação.
    override fun onTaskRemoved(rootIntent: Intent?) { super.onTaskRemoved(rootIntent) }

    override fun onDestroy() {
        encerrando = true
        val r = sala
        sala = null
        if (r != null) CoroutineScope(Dispatchers.Default).launch { try { r.disconnect() } catch (e: Throwable) {} }
        soltar()
        super.onDestroy()
    }
}
