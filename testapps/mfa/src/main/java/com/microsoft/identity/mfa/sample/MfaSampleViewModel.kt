// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.microsoft.identity.nativeauth.mfa.MfaAction
import com.microsoft.identity.nativeauth.mfa.MfaAuthSession
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationParameters
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationResult
import com.microsoft.identity.nativeauth.mfa.MfaSdkException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Holds screen work without saving activation or decision inputs across process recreation. */
class MfaSampleViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as MfaSampleApplication
    internal val environment = app.environment
    internal val sessions = app.sessions
    internal val notice = app.notice
    internal val delivery: StateFlow<String> = app.delivery
    internal val tap: StateFlow<String> = app.tap
    internal val handoff = app.handoff
    internal val portalHandoff = app.portalHandoff
    internal val portalIntentAdapter = app.portalIntentAdapter
    private val mutablePageToOpen = MutableStateFlow<SetupLocation?>(null)
    internal val pageToOpen: StateFlow<SetupLocation?> = mutablePageToOpen
    internal var embeddedPageOpen = false
    internal val accounts = app.accounts
    internal fun wasTapped(session: MfaAuthSession) = app.tappedGuid == session.guid
    internal val operations = app.operations

    init {
        viewModelScope.launch {
            var first = true
            portalHandoff.state.collect {
                if (first || it.phase == MfaHandoffPhase.SUCCEEDED) {
                    first = false
                    try {
                        app.readAccounts()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        app.reportFailure(error)
                    }
                }
            }
        }
    }

    internal val selection: StateFlow<Enrollment?> = app.selection

    internal fun canChooseAccount() = operations.canChangeAccount && handoff.requests.canPrepare() &&
        portalHandoff.state.value.phase !in setOf(MfaHandoffPhase.AWAITING_CONFIRMATION, MfaHandoffPhase.SUBMITTING)

    internal fun signIn(browser: BrowserSignIn) {
        if (!canChooseAccount()) return
        operations.browser {
            app.selection.value = null
            app.report("Choose the work or school account to enroll.")
            try {
                app.selection.value = browser.enrollment()
                app.report("Signed in — use fresh pairing data for this account.")
            } catch (error: CancellationException) {
                throw error
            } catch (_: AuthCancelled) {
                app.report("Sign-in cancelled — sign in before enrolling.")
            } catch (_: Exception) {
                app.report("Sign-in failed — check tenant, browser and app registration.")
            }
        }
    }

    internal fun delete(method: MfaRegistrationResult?, browser: BrowserSignIn) {
        if (method == null || accounts.value?.contains(method) != true || !canChooseAccount()) return
        operations.browser {
            app.report("Authorize deletion as the account shown on the method.")
            try {
                deleteConfirmed(method.registrationId, accounts.value.orEmpty().map { it.registrationId },
                    { environment.manager.deleteAuthMethod(it, browser.provider) }, app::removeMethod)
            } catch (error: CancellationException) {
                app.report(deleteFailure(null))
                throw error
            } catch (_: AuthCancelled) {
                app.report("Delete cancelled — method retained.")
            } catch (_: WrongAccount) {
                app.report(deleteFailure("ACCOUNT_MISMATCH"))
            } catch (_: AuthFailed) {
                app.report("Delete failed — check browser sign-in, consent and verification.")
            } catch (error: Exception) {
                app.report(deleteFailure((error as? MfaSdkException)?.errorMessage))
            }
        }
    }

    private fun pushRegistrationReady(): Boolean =
        operations.canChangeAccount && environment.setup.value.ready && selection.value != null

    internal fun registrationReady(): Boolean = pushRegistrationReady() &&
        portalHandoff.state.value.phase !in setOf(
            MfaHandoffPhase.AWAITING_CONFIRMATION, MfaHandoffPhase.SUBMITTING)

    internal fun portalRegistrationReady(): Boolean = pushRegistrationReady() &&
        handoff.requests.canPrepare() && portalHandoff.state.value.phase != MfaHandoffPhase.SUBMITTING

    internal fun confirmPortal(id: String) {
        if (!portalRegistrationReady()) {
            app.report("REGISTRATION_NOT_READY_OR_CONTROLLED_PAGE_ACTIVE")
        } else if (!portalHandoff.confirm(id)) {
            app.report("PORTAL_REQUEST_EXPIRED_OR_ALREADY_USED")
        }
    }

    internal fun portalReceipt(receipt: MfaHandoffReceipt) {
        if (receipt.errorCode == HandoffError.INVALID_CONFIGURATION) {
            app.report("Sign in with MSAL first, then obtain a fresh setup link.")
        } else if (receipt.disposition != MfaHandoffDisposition.IGNORED) {
            app.report("PORTAL_HANDOFF_${receipt.disposition.name}")
        }
    }

    internal fun portalUnavailable(error: Exception) = app.reportFailure(error)

    internal fun pageRegistrationReady(): Boolean = registrationReady()

    internal fun register(input: MfaRegistrationParameters) {
        if (!registrationReady() || !handoff.requests.canPrepare()) {
            app.report("REGISTRATION_NOT_READY_OR_PAGE_ACTIVE")
            return
        }
        operations.enrollment { enroll(input) }
    }

    private suspend fun enroll(input: MfaRegistrationParameters, requestId: String? = null) {
        try {
            check(input.expectedAccount == selection.value?.account)
            app.report("REGISTERING")
            environment.manager.registerAuthMethod(input)
            // Only this invocation's return confirms this request, never a restored SDK status.
            requestId?.let { handoff.requests.complete(it, true) }
            app.readAccounts()
            app.report("REGISTERED")
        } catch (error: Exception) {
            requestId?.let { handoff.requests.complete(it, false) }
            throw error
        }
    }

    internal fun preparePage(input: MfaRegistrationParameters, source: SetupSource) {
        if (!pageRegistrationReady() || !handoff.requests.canPrepare()) {
            app.report("REGISTRATION_NOT_READY_OR_PAGE_ACTIVE")
            return
        }
        operations.enrollment {
            mutablePageToOpen.value = handoff.prepare(input, source)
            app.report("CONTROLLED_PAGE_READY")
        }
    }

    internal fun pageOpened() {
        mutablePageToOpen.value = null
    }

    internal fun receiveSetup(uri: String, source: SetupSource) {
        if (!handoff.requests.receive(uri, source)) app.report("PAGE_REQUEST_INVALID_EXPIRED_OR_ALREADY_USED")
    }

    internal fun confirmSetup(id: String) {
        if (!pageRegistrationReady()) {
            handoff.requests.cancel(id, notReady = true)
            app.report("REGISTRATION_NOT_READY")
            return
        }
        val input = handoff.requests.consume(id) ?: run {
            app.report("PAGE_REQUEST_INVALID_EXPIRED_OR_ALREADY_USED")
            return
        }
        operations.enrollment { enroll(input, id) }
    }

    internal fun pageUnavailable(id: String) {
        handoff.requests.cancel(id)
        app.report("SETUP_PAGE_UNAVAILABLE_USE_SUPPORTED_BROWSER_OR_WEBVIEW")
    }

    internal fun reportInvalidInput() = app.report("ENTER_ONLY_QR_OR_COMPLETE_MANUAL_ACTIVATION")

    internal fun reportInvalidPage() = app.report("PAGE_REQUEST_INVALID_EXPIRED_OR_ALREADY_USED")

    internal fun refresh() = operations.request {
        app.readAccounts()
        app.pullSessions()
        app.report("PULL_COMPLETE")
    }

    internal fun decide(session: MfaAuthSession, approve: Boolean, number: String) = operations.request {
        if (sessions.value.none { it === session }) return@request
        try {
            val action = if (approve) MfaAction.Approve(number.takeIf { session.requiresNumberMatching })
                else MfaAction.Deny
            val decision = environment.manager.respond(session, action)
            app.removeSession(session)
            app.report(decision.name)
        } catch (error: MfaSdkException) {
            if (!error.isInvalidCode()) app.removeSession(session)
            if (error.isRegistrationNotFound()) app.readAccounts()
            throw error
        } catch (error: Exception) {
            app.removeSession(session)
            throw error
        }
    }

    internal fun retrySetup() = app.retrySetup()
}

/** Process-wide foreground operations, started and completed on the main thread. */
internal class SampleOperations(
    private val scope: CoroutineScope,
    private val reportFailure: (Exception) -> Unit
) {
    private val mutableBrowserBusy = MutableStateFlow(false)
    private val mutableRequestBusy = MutableStateFlow(false)
    val browserBusy: StateFlow<Boolean> = mutableBrowserBusy
    val requestBusy: StateFlow<Boolean> = mutableRequestBusy
    val canChangeAccount get() = !browserBusy.value && !requestBusy.value

    fun browser(block: suspend () -> Unit) {
        if (canChangeAccount) operation(mutableBrowserBusy, block)
    }

    fun enrollment(block: suspend () -> Unit) {
        if (canChangeAccount) operation(mutableRequestBusy, block)
    }

    // The browser may itself be waiting for this device to answer a challenge.
    fun request(block: suspend () -> Unit) {
        if (!requestBusy.value) operation(mutableRequestBusy, block)
    }

    private fun operation(busy: MutableStateFlow<Boolean>, block: suspend () -> Unit) {
        busy.value = true
        // Enrollment survives Activity/ViewModel destruction. Process loss is not replayed.
        scope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportFailure(error)
            } finally {
                busy.value = false
            }
        }
    }
}
