package com.matheus.trakvion.ads

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd
import com.matheus.trakvion.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Anúncio de abertura do app (Etapa 5.1), seguindo [OpenAdPolicy].
 *
 * Quando a abertura pode ter anúncio, a tela de abertura ([splashVisible]) cobre o app enquanto o
 * anúncio carrega, por no máximo [OpenAdPolicy.LOAD_TIMEOUT_MS]. O anúncio só aparece enquanto essa
 * tela está na frente; se demorar, se o usuário tocar em "Pular" ou se der erro, a tela some e o app
 * segue sem anúncio. Nunca aparece no meio do uso.
 */
class OpenAdController(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("open_ad", Context.MODE_PRIVATE)

    /** Só a primeira tela do processo pode pedir anúncio. */
    private val checkedThisProcess = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _splashVisible = MutableStateFlow(false)

    /** true enquanto a tela de abertura espera o anúncio (ou enquanto o anúncio está na frente). */
    val splashVisible: StateFlow<Boolean> = _splashVisible.asStateFlow()

    /** Número da tentativa atual; uma resposta atrasada de tentativa encerrada é ignorada. */
    private var attempt = 0
    private var waitingForAd = false
    private val timeout = Runnable { finish("tempo esgotado") }

    /**
     * Chamado no onCreate da tela principal, antes de desenhar a tela. [isPlaying] é consultado de
     * novo na hora de mostrar, porque o músico pode dar play (pedal MIDI) enquanto o anúncio carrega.
     */
    fun onMainScreenCreated(
        activity: Activity,
        lifecycleOwner: LifecycleOwner,
        intent: Intent?,
        recreated: Boolean,
        isPlaying: () -> Boolean,
    ) {
        val first = checkedThisProcess.compareAndSet(false, true) && !recreated
        val fromLauncher = intent?.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        val now = System.currentTimeMillis()
        val playingNow = isPlaying()
        Log.i(TAG, "Abertura: primeira=$first icone=$fromLauncher tocando=$playingNow ultimo=${lastShownAt()}")
        if (!OpenAdPolicy.mayRequest(first, fromLauncher, playingNow, lastShownAt(), now)) return

        val myAttempt = ++attempt
        waitingForAd = true
        _splashVisible.value = true
        mainHandler.postDelayed(timeout, OpenAdPolicy.LOAD_TIMEOUT_MS)

        val requestedAt = SystemClock.elapsedRealtime()
        // O kit pede para iniciar fora da thread principal (evita travar a abertura).
        Thread({
            try {
                MobileAds.initialize(appContext) {}
            } catch (t: Throwable) {
                Log.w(TAG, "Falha ao iniciar o kit de anúncios", t)
                mainHandler.post { if (myAttempt == attempt) finish("falha no kit") }
                return@Thread
            }
            Log.i(TAG, "Kit iniciado em ${SystemClock.elapsedRealtime() - requestedAt} ms")
            mainHandler.post {
                if (myAttempt == attempt && waitingForAd) {
                    load(activity, lifecycleOwner, requestedAt, myAttempt, isPlaying)
                }
            }
        }, "trakvion-ads-init").start()
    }

    /** Botão "Pular" ou voltar na tela de abertura. */
    fun skip() = finish("pulou")

    /** Encerra a espera: a tela de abertura some e uma resposta atrasada é ignorada. */
    private fun finish(reason: String) {
        if (!_splashVisible.value && !waitingForAd) return
        Log.i(TAG, "Tela de abertura encerrada: $reason")
        mainHandler.removeCallbacks(timeout)
        waitingForAd = false
        attempt++
        _splashVisible.value = false
    }

    private fun load(
        activity: Activity,
        lifecycleOwner: LifecycleOwner,
        requestedAt: Long,
        myAttempt: Int,
        isPlaying: () -> Boolean,
    ) {
        try {
            AppOpenAd.load(
                appContext,
                BuildConfig.OPEN_AD_UNIT_ID,
                AdRequest.Builder().build(),
                object : AppOpenAd.AppOpenAdLoadCallback() {
                    override fun onAdLoaded(ad: AppOpenAd) {
                        val elapsed = SystemClock.elapsedRealtime() - requestedAt
                        if (myAttempt != attempt || !waitingForAd) {
                            Log.i(TAG, "Carregou em $elapsed ms, mas a espera já tinha acabado")
                            return
                        }
                        val visible = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            !activity.isFinishing
                        val playing = isPlaying()
                        Log.i(TAG, "Carregou em $elapsed ms (tela na frente=$visible, tocando=$playing)")
                        if (!OpenAdPolicy.mayShow(elapsed, visible, playing)) {
                            finish("não pode mostrar agora")
                            return
                        }
                        // Daqui em diante o anúncio está na frente: o tempo esgotado não vale mais,
                        // e a tela de abertura fica por trás até o usuário fechar o anúncio.
                        mainHandler.removeCallbacks(timeout)
                        waitingForAd = false
                        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                            override fun onAdShowedFullScreenContent() {
                                prefs.edit().putLong(KEY_LAST_SHOWN, System.currentTimeMillis()).apply()
                                Log.i(TAG, "Anúncio apareceu")
                            }

                            override fun onAdDismissedFullScreenContent() {
                                Log.i(TAG, "Anúncio fechado")
                                _splashVisible.value = false
                            }

                            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                                Log.w(TAG, "Anúncio não apareceu: ${error.message}")
                                _splashVisible.value = false
                            }
                        }
                        ad.show(activity)
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        Log.w(TAG, "Anúncio não carregou em ${SystemClock.elapsedRealtime() - requestedAt} ms: ${error.code} ${error.message}")
                        if (myAttempt == attempt) finish("não carregou")
                    }
                },
            )
        } catch (t: Throwable) {
            // O app nunca pode deixar de abrir por causa do anúncio.
            Log.w(TAG, "Falha no kit de anúncios", t)
            finish("erro")
        }
    }

    private fun lastShownAt(): Long = prefs.getLong(KEY_LAST_SHOWN, 0L)

    private companion object {
        const val TAG = "TrakvionAds"
        const val KEY_LAST_SHOWN = "last_shown_at"
    }
}
