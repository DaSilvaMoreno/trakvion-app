package com.matheus.trakvion.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import com.matheus.trakvion.MainActivity
import com.matheus.trakvion.R
import com.matheus.trakvion.TrakvionApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Serviço em primeiro plano (tipo mediaPlayback) que mantém o processo vivo enquanto a sessão toca,
 * com a tela minimizada ou bloqueada. Não é dono do motor: só observa o PlaybackController e repassa
 * os comandos da notificação, da tela de bloqueio e dos botões do fone.
 *
 *  - Tocando (ou trocando sozinho para a próxima música): em primeiro plano, notificação fixa.
 *  - Pausado: sai do primeiro plano e deixa a notificação (com play) dispensável.
 *  - Parado, descarregado ou com erro: remove a notificação e encerra.
 */
class PlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var controller: PlaybackController
    private lateinit var mediaSession: MediaSession
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        controller = (application as TrakvionApplication).playback
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_playback), NotificationManager.IMPORTANCE_LOW)
        )
        val playback = controller
        mediaSession = MediaSession(this, "Trakvion").apply {
            // Tela de bloqueio e botões do fone (play/pause) chegam aqui.
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = playback.onPlay()
                override fun onPause() = playback.onPause()
                override fun onStop() = playback.onStop()
            })
            isActive = true
        }
        // O serviço só é iniciado com startForegroundService: entra em primeiro plano antes de tudo.
        // Senão, iniciado parado (ex.: "fechar" da notificação com o app recriado), o render abaixo
        // encerraria o serviço antes e o Android 12+ fecha o app (visto no celular, Android 14).
        enterForeground(buildNotification(controller.transport.status.value, sessionName()))
        scope.launch {
            combine(controller.transport.status, controller.setlist) { status, setlist ->
                status to (setlist.current?.name ?: getString(R.string.session_unnamed))
            }.collect { (status, name) -> render(status, name) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Iniciado com startForegroundService: precisa entrar em primeiro plano já.
        val status = controller.transport.status.value
        enterForeground(buildNotification(status, sessionName()))
        when (intent?.action) {
            ACTION_PLAY -> controller.onPlay()
            ACTION_PAUSE -> controller.onPause()
            ACTION_STOP -> controller.onStop()
            ACTION_CLOSE -> controller.onClose()
        }
        render(controller.transport.status.value, sessionName())
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        mediaSession.release()
        super.onDestroy()
    }

    private fun sessionName() = controller.setlist.value.current?.name ?: getString(R.string.session_unnamed)

    private fun render(status: TransportStatus, name: String) {
        mediaSession.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, name)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, status.durationMs)
                .build()
        )
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setState(
                    when (status.state) {
                        TransportState.Playing -> PlaybackState.STATE_PLAYING
                        TransportState.Paused -> PlaybackState.STATE_PAUSED
                        TransportState.Loading, TransportState.Finished -> PlaybackState.STATE_BUFFERING
                        TransportState.Error -> PlaybackState.STATE_ERROR
                        else -> PlaybackState.STATE_STOPPED
                    },
                    status.displayMs,
                    if (status.state == TransportState.Playing) 1f else 0f,
                )
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
                .build()
        )

        val notification = buildNotification(status, name)
        when (status.state) {
            // "Finished" = troca automática para a próxima: continua em primeiro plano.
            TransportState.Playing, TransportState.Loading, TransportState.Finished -> enterForeground(notification)
            TransportState.Paused -> {
                if (foreground) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                    foreground = false
                }
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
            }
            // "Pronto" entre a carga e o play da troca automática: não encerra no meio da troca.
            else -> if (controller.switching.value) enterForeground(notification) else {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                foreground = false
                stopSelf()
            }
        }
    }

    private fun enterForeground(notification: Notification) {
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            foreground = true
        } catch (e: RuntimeException) {
            // Android 12+ pode recusar sair do segundo plano fora das exceções permitidas. O áudio
            // continua; só a proteção contra o encerramento do processo fica ausente.
            Log.w(TAG, "Não foi possível entrar em primeiro plano", e)
        }
    }

    private fun buildNotification(status: TransportStatus, name: String): Notification {
        val playing = status.state == TransportState.Playing || status.state == TransportState.Loading ||
            status.state == TransportState.Finished
        val toggle = if (playing) {
            action(R.drawable.ic_notification_pause, R.string.transport_pause, ACTION_PAUSE)
        } else {
            action(R.drawable.ic_notification_play, R.string.transport_play, ACTION_PLAY)
        }
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(name)
            .setContentText(getString(if (playing) R.string.transport_state_playing else R.string.transport_state_paused))
            .setContentIntent(openApp)
            .setDeleteIntent(servicePendingIntent(ACTION_CLOSE))
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(toggle)
            .addAction(action(R.drawable.ic_notification_stop, R.string.transport_stop, ACTION_STOP))
            .addAction(action(R.drawable.ic_notification_close, R.string.notification_close, ACTION_CLOSE))
            .setStyle(Notification.MediaStyle().setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0, 1))
            .build()
    }

    private fun action(icon: Int, label: Int, intentAction: String) =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(label), servicePendingIntent(intentAction)).build()

    // getForegroundService: se o sistema tiver encerrado o serviço pausado, o toque na notificação
    // o recria e ele entra em primeiro plano imediatamente em onStartCommand.
    private fun servicePendingIntent(intentAction: String): PendingIntent =
        PendingIntent.getForegroundService(
            this, intentAction.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(intentAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private companion object {
        const val TAG = "TrakvionService"
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 1
        const val ACTION_PLAY = "com.matheus.trakvion.action.PLAY"
        const val ACTION_PAUSE = "com.matheus.trakvion.action.PAUSE"
        const val ACTION_STOP = "com.matheus.trakvion.action.STOP"
        const val ACTION_CLOSE = "com.matheus.trakvion.action.CLOSE"
    }
}
