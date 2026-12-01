package com.owlynights.scalablecapitalwidgets.login

import android.content.Context
import android.content.Intent
import com.owlynights.scalablecapitalwidgets.AppGraph
import com.owlynights.scalablecapitalwidgets.MainActivity
import com.owlynights.scalablecapitalwidgets.data.LoginStage
import com.owlynights.scalablecapitalwidgets.data.PendingLogin
import com.owlynights.scalablecapitalwidgets.telemetry.Telemetry
import com.owlynights.scalablecapitalwidgets.widget.WidgetTicker
import com.owlynights.scalablecapitalwidgets.widget.WidgetUpdater
import com.owlynights.scalablecapitalwidgets.work.RefreshWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface LoginUi {
    data object Idle : LoginUi
    data object Starting : LoginUi

    /** [openBrowser] is false when resuming, so the login page isn't opened a second time. */
    data class AwaitingBrowser(val userCode: String, val url: String, val openBrowser: Boolean) : LoginUi
    data object AwaitingSecondFactor : LoginUi
    data object LoadingPortfolio : LoginUi
    data class Failed(val message: String) : LoginUi
}

/**
 * Runs the device-code login for the whole app rather than one screen. While the user is in
 * the browser the app sits in the background, where phones like to freeze or kill it; the
 * pending login is saved at every step and [resume] picks it up again on the next start.
 */
class LoginController(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow<LoginUi>(LoginUi.Idle)
    val state: StateFlow<LoginUi> = _state.asStateFlow()

    private var job: Job? = null
    private var current: PendingLogin? = null

    fun start() {
        job?.cancel()
        job = scope.launch {
            _state.value = LoginUi.Starting
            Telemetry.event(app, "login_step", "step" to "started")
            try {
                val pending = AppGraph.get(app).sessions.beginLogin()
                run(pending, resumed = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** Continues a login that was interrupted because the system killed the app. */
    fun resume() {
        if (job?.isActive == true) return
        val pending = AppGraph.get(app).sessions.restorePendingLogin() ?: return
        Telemetry.event(app, "login_step", "step" to "resumed")
        job = scope.launch {
            try {
                run(pending, resumed = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        val pending = current
        current = null
        _state.value = LoginUi.Idle
        scope.launch { AppGraph.get(app).sessions.abandonLogin(pending) }
    }

    private suspend fun run(pending: PendingLogin, resumed: Boolean) {
        current = pending
        val graph = AppGraph.get(app)
        val code = pending.deviceCode.userCode
        graph.sessions.completeLogin(pending, pollImmediately = resumed) { stage ->
            _state.value = when (stage) {
                LoginStage.WaitingForBrowser -> LoginUi.AwaitingBrowser(code, pending.loginUrl, openBrowser = !resumed)
                LoginStage.BrowserConfirmed -> {
                    closeBrowser()
                    LoginUi.LoadingPortfolio
                }
                LoginStage.WaitingForSecondFactor -> {
                    Telemetry.event(app, "login_step", "step" to "second_factor")
                    LoginUi.AwaitingSecondFactor
                }
                LoginStage.LoadingPortfolio -> LoginUi.LoadingPortfolio
            }
        }
        current = null
        Telemetry.event(app, "login_step", "step" to "success")
        graph.settings.clearAccount()
        runCatching { graph.repository.loadFirstName() }
        runCatching { graph.repository.refresh() }
        RefreshWorker.schedule(app, graph.settings.current.refreshMinutes)
        runCatching { WidgetTicker.sync(app) }
        WidgetUpdater.updateAll(app)
        _state.value = LoginUi.Idle
    }

    private fun fail(e: Exception) {
        current = null
        // Only the error type: messages can contain server details.
        Telemetry.event(app, "login_step", "step" to "failed", "error" to e.javaClass.simpleName)
        _state.value = LoginUi.Failed(e.message ?: e.javaClass.simpleName)
    }

    /**
     * Brings the app back to the front. The login page is a Custom Tab on top of the app in the
     * same task, so clearing back to the app's activity closes it.
     */
    private fun closeBrowser() {
        val intent = Intent(app, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        runCatching { app.startActivity(intent) }
    }
}
