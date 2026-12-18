// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.microsoft.identity.nativeauth.mfa.MfaAuthSession
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationResult
import com.microsoft.identity.nativeauth.mfa.MfaSdkException
import com.microsoft.identity.mfa.sample.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal fun AlertDialog.showSecurely() {
    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    show()
}

/** Single-screen, foreground-only enrollment and explicit user decision sample. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var model: MfaSampleViewModel
    private val decisionButtons = mutableListOf<Button>()
    private var lastSessions: List<MfaAuthSession>? = null
    private var embeddedPage: EmbeddedSetupPage? = null
    private var confirmation: AlertDialog? = null
    private var deletion: AlertDialog? = null
    private val deleteButtons = mutableListOf<Button>()
    private var confirmationId: String? = null
    private var portalPage: RealPortalPage? = null
    private lateinit var portalUi: PortalEnrollmentUi
    private var portalApproval: AlertDialog? = null
    private var portalApprovalStatus: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom
            )
            insets
        }
        model = ViewModelProvider(
            this, ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        )[MfaSampleViewModel::class.java]
        portalUi = PortalEnrollmentUi(this, model.portalHandoff,
            model::portalRegistrationReady, model::confirmPortal)
        binding.modeLabel.text = model.environment.modeLabel
        binding.signIn.setOnClickListener {
            clearActivationInputs()
            model.signIn(BrowserSignIn(this))
        }
        binding.registerQr.setOnClickListener {
            val input = model.selection.value?.qr(binding.qrInput.text.toString()) ?: return@setOnClickListener
            clearActivationInputs()
            if (input.text.isBlank()) return@setOnClickListener model.reportInvalidInput()
            model.register(input)
        }
        binding.registerManual.setOnClickListener {
            val input = model.selection.value?.manual(
                binding.codeInput.text.toString(), binding.urlInput.text.toString()
            ) ?: return@setOnClickListener
            clearActivationInputs()
            if (input.code.isBlank() || input.url.isBlank()) return@setOnClickListener model.reportInvalidInput()
            model.register(input)
        }
        binding.openEmbeddedSetup.setOnClickListener { prepareSetup(SetupSource.EMBEDDED) }
        binding.openBrowserSetup.setOnClickListener { prepareSetup(SetupSource.BROWSER) }
        binding.openEntraWebView.setOnClickListener { openPortal() }
        binding.showPortalStatus.setOnClickListener { portalUi.show() }
        binding.returnSetup.setOnClickListener {
            model.handoff.location.value?.let(::openSetup)
        }
        binding.clearSetup.setOnClickListener {
            closeEmbeddedPage()
            model.handoff.clear()
        }
        binding.refresh.setOnClickListener { model.refresh() }
        binding.retrySetup.setOnClickListener { model.retrySetup() }
        binding.requestPermission.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
        observeState()
        consumeIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::model.isInitialized) {
            showPermissionStatus()
            if (model.embeddedPageOpen && embeddedPage == null) {
                model.handoff.location.value?.let(::openSetup)
            }
        }
    }

    override fun onStop() {
        clearActivationInputs()
        clearNumberInputs(binding.challenges)
        super.onStop()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.environment.setup.collect { setup ->
                        binding.setupStatus.text = when (setup) {
                            SampleSetup.FIREBASE_SETUP_REQUIRED -> getString(R.string.setup_required)
                            SampleSetup.REENROLLMENT_REQUIRED -> "Re-enrollment required — replace marked methods, then retry push setup."
                            SampleSetup.UPDATE_UNCERTAIN -> "UPDATE_UNCERTAIN — do not retry. Contact the service owner."
                            else -> "Push setup: ${setup.name}"
                        }
                        updateButtons()
                    }
                }
                launch {
                    model.notice.collect {
                        binding.notice.text = it
                        portalApprovalStatus?.text = it
                    }
                }
                launch {
                    model.selection.collect {
                        binding.identity.text = when {
                            !BuildConfig.MSAL_CONFIGURED -> "MSAL setup required — configure client, tenant and signing hash in local.properties."
                            BuildConfig.CUSTOMER_APP_ID.isEmpty() -> "Enrollment blocked — set the provisioned mfaCustomerAppId in local.properties."
                            it == null -> "Sign in before using any enrollment option."
                            else -> "Signed in: ${it.account.username}"
                        }
                        updateButtons()
                    }
                }
                launch { model.accounts.collect { renderMethods() } }
                launch { model.environment.staleMethods.collect { renderMethods() } }
                launch { model.sessions.collect { renderSessions(it) } }
                launch { model.delivery.collect { binding.deliveryStatus.text = getString(R.string.delivery_status, it) } }
                launch { model.tap.collect { binding.tapStatus.text = getString(R.string.tap_status, it) } }
                launch { model.operations.requestBusy.collect { updateButtons() } }
                launch { model.operations.browserBusy.collect { updateButtons() } }
                launch {
                    model.pageToOpen.collect { location ->
                        if (location != null) {
                            model.pageOpened()
                            openSetup(location)
                        }
                    }
                }
                launch {
                    model.handoff.requests.state.collect { request ->
                        binding.pageStatus.text = request?.phase?.message ?: getString(R.string.no_setup_page)
                        renderConfirmation(request)
                        if (request == null) closeEmbeddedPage()
                        updateButtons()
                    }
                }
                launch { model.handoff.location.collect { updateButtons() } }
                launch {
                    model.portalHandoff.state.collect {
                        binding.portalStatus.text = portalUi.statusText(it)
                        portalUi.render(it)
                        updateButtons()
                    }
                }
            }
        }
    }

    private fun updateButtons() {
        val available = !model.operations.requestBusy.value
        binding.signIn.isEnabled = model.canChooseAccount() && BuildConfig.MSAL_CONFIGURED &&
            BuildConfig.CUSTOMER_APP_ID.isNotEmpty()
        deleteButtons.forEach { it.isEnabled = model.canChooseAccount() && BuildConfig.MSAL_CONFIGURED }
        binding.registerQr.isEnabled = model.registrationReady() && model.handoff.requests.canPrepare()
        binding.registerManual.isEnabled = binding.registerQr.isEnabled
        binding.openEmbeddedSetup.isEnabled = model.pageRegistrationReady() && model.handoff.requests.canPrepare()
        binding.openBrowserSetup.isEnabled = binding.openEmbeddedSetup.isEnabled
        binding.returnSetup.isEnabled = model.handoff.location.value != null
        binding.clearSetup.isEnabled = model.handoff.location.value != null
        confirmation?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = model.pageRegistrationReady()
        portalUi.updateButtons()
        binding.openEntraWebView.isEnabled = portalPage == null && embeddedPage == null &&
            model.portalRegistrationReady()
        binding.showPortalStatus.isEnabled = model.portalHandoff.state.value.requestId != null
        binding.refresh.isEnabled = available
        binding.retrySetup.isEnabled = model.operations.canChangeAccount && model.environment.setup.value in setOf(
            SampleSetup.FIREBASE_SETUP_REQUIRED, SampleSetup.TOKEN_ACQUISITION_FAILED,
            SampleSetup.UPDATE_COMPLETE, SampleSetup.CHANGED_TOKEN_UPDATE_COMPLETE, SampleSetup.REENROLLMENT_REQUIRED)
        decisionButtons.forEach { it.isEnabled = available }
    }

    private fun renderMethods() {
        val rows = model.accounts.value
        binding.accounts.text = when {
            rows == null -> getString(R.string.accounts_unavailable)
            rows.isEmpty() -> getString(R.string.no_accounts)
            else -> ""
        }
        binding.methods.removeAllViews()
        deleteButtons.clear()
        rows.orEmpty().forEach { method ->
            val label = "${method.accountName.take(160)} · ${method.username.take(160)}\nMethod: ${method.registrationId}"
            binding.methods.addView(TextView(this).apply {
                isSaveEnabled = false
                text = if (method.registrationId in model.environment.staleMethods.value)
                    "$label\nRe-enrollment required" else label
            })
            val button = Button(this).apply {
                setText(R.string.delete_method)
                setOnClickListener { confirmDelete(method, label) }
            }
            binding.methods.addView(button)
            deleteButtons.add(button)
        }
        updateButtons()
    }

    private fun confirmDelete(method: MfaRegistrationResult, label: String) {
        if (deletion?.isShowing == true) return
        deletion = AlertDialog.Builder(this)
            .setTitle(R.string.delete_method)
            .setMessage("$label\n\n${getString(R.string.delete_warning)}")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete_confirm) { _, _ -> model.delete(method, BrowserSignIn(this)) }
            .create().also { it.showSecurely() }
    }

    private fun renderSessions(sessions: List<MfaAuthSession>) {
        if (lastSessions == sessions) return
        lastSessions = sessions
        binding.challenges.removeAllViews()
        decisionButtons.clear()
        if (sessions.isEmpty()) {
            binding.challenges.addView(TextView(this).apply { setText(R.string.no_sessions) })
        }
        sessions.forEach { session ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 16, 0, 16)
                isSaveEnabled = false
            }
            row.addView(TextView(this).apply {
                val account = model.accounts.value?.singleOrNull { it.registrationId == session.registrationId }
                val selected = if (model.wasTapped(session)) getString(R.string.tapped_request) + "\n" else ""
                text = "$selected${(account?.accountName ?: session.accountName).take(160)}\n" +
                    (account?.username ?: session.username).take(160)
                isSaveEnabled = false
            })
            val number = EditText(this).apply {
                setHint(R.string.number_hint)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                isSaveEnabled = false
                if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                visibility = if (session.requiresNumberMatching) View.VISIBLE else View.GONE
            }
            row.addView(number)
            if (!session.requiresNumberMatching) {
                row.addView(TextView(this).apply { setText(R.string.number_not_required) })
            }
            listOf(true, false).forEach { approve ->
                val button = Button(this).apply {
                    setText(if (approve) R.string.approve else R.string.deny)
                    setOnClickListener {
                        val answer = if (approve) number.text.toString() else ""
                        number.text.clear()
                        model.decide(session, approve, answer)
                    }
                }
                decisionButtons.add(button)
                row.addView(button)
            }
            binding.challenges.addView(row)
        }
        if (sessions.isNotEmpty()) showPortalApproval()
        updateButtons()
    }

    private fun showPortalApproval() {
        if (portalPage == null || portalApproval != null || isFinishing || isDestroyed) return
        val challenges = binding.challenges
        val parent = challenges.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(challenges)
        val originalParams = challenges.layoutParams
        val status = TextView(this).apply {
            id = R.id.portalApprovalStatus
            text = model.notice.value
            isSaveEnabled = false
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        parent.removeView(challenges)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
            isSaveEnabled = false
            addView(status)
            addView(challenges, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(this).apply {
            isSaveEnabled = false
            addView(content)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.portal_review_sign_in)
            .setView(scroll)
            .setNegativeButton(R.string.portal_back_to_website, null)
            .create()
        portalApproval = dialog
        portalApprovalStatus = status
        dialog.setOnDismissListener {
            clearNumberInputs(challenges)
            (challenges.parent as? ViewGroup)?.removeView(challenges)
            parent.addView(challenges, index.coerceAtMost(parent.childCount), originalParams)
            portalApproval = null
            portalApprovalStatus = null
        }
        dialog.setCanceledOnTouchOutside(false)
        dialog.showSecurely()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).id = R.id.portalBackToWebsite
    }

    private fun consumeIncomingIntent(source: Intent?) {
        if (source == null) return
        val receipt = model.portalIntentAdapter.receive(source)
        if (receipt.disposition != MfaHandoffDisposition.IGNORED) {
            model.portalReceipt(receipt)
            source.data = null
            source.replaceExtras(null as Bundle?)
            source.action = null
            setIntent(Intent())
            return
        }
        if (source.action == Intent.ACTION_VIEW || source.data != null) {
            if (source.action == Intent.ACTION_VIEW && source.selector == null) {
                model.receiveSetup(source.dataString.orEmpty(), SetupSource.BROWSER)
            } else {
                model.reportInvalidPage()
            }
            // Page intents never enter the push dispatcher, including untrusted extras.
            source.data = null
            source.replaceExtras(null as Bundle?)
            source.action = null
        }
        source.replaceExtras(null as Bundle?)
        setIntent(Intent())
    }

    private fun openPortal() {
        if (portalPage != null || embeddedPage != null) return
        try {
            portalPage = RealPortalPage(this, model.portalHandoff,
                onReceipt = {
                    model.portalReceipt(it)
                    if (it.disposition != MfaHandoffDisposition.STAGED) {
                        Toast.makeText(this, "Portal handoff: ${it.disposition.name}", Toast.LENGTH_LONG).show()
                    }
                },
                onReviewSignIn = ::showPortalApproval,
                onClose = {
                    portalApproval?.dismiss()
                    portalPage = null
                    updateButtons()
                })
            // Bring native state back above the page without replacing the WebView/document.
            portalUi.dispose()
            portalUi.show()
            if (model.sessions.value.isNotEmpty()) showPortalApproval()
        } catch (error: Exception) {
            model.portalUnavailable(error)
            Toast.makeText(this, if (error is MfaSdkException) error.category().name
                else "PORTAL_WEBVIEW_UNAVAILABLE", Toast.LENGTH_LONG).show()
        }
        updateButtons()
    }

    private fun prepareSetup(source: SetupSource) {
        val enrollment = model.selection.value ?: return
        val qr = binding.qrInput.text.toString()
        val code = binding.codeInput.text.toString()
        val url = binding.urlInput.text.toString()
        clearActivationInputs()
        val input = when {
            qr.isNotBlank() && code.isBlank() && url.isBlank() -> enrollment.qr(qr)
            qr.isBlank() && code.isNotBlank() && url.isNotBlank() -> enrollment.manual(code, url)
            else -> {
                model.reportInvalidInput()
                return
            }
        }
        model.preparePage(input, source)
    }

    private fun openSetup(location: SetupLocation) {
        if (model.handoff.requests.current()?.id != location.request.id) {
            model.reportInvalidPage()
            return
        }
        if (location.request.source == SetupSource.BROWSER) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(location.pageUrl))
                    .addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                model.pageUnavailable(location.request.id)
            } catch (_: SecurityException) {
                model.pageUnavailable(location.request.id)
            }
        } else if (embeddedPage == null) {
            if (Build.VERSION.SDK_INT < 24) {
                model.pageUnavailable(location.request.id)
                return
            }
            try {
                model.embeddedPageOpen = true
                embeddedPage = EmbeddedSetupPage(
                    this, location, model.handoff.requests,
                    onSetup = { model.receiveSetup(it, SetupSource.EMBEDDED) },
                    onClose = {
                        embeddedPage = null
                        model.embeddedPageOpen = false
                        model.handoff.requests.cancel(location.request.id)
                    }
                )
                confirmation?.dismiss()
                confirmation = null
                confirmationId = null
                renderConfirmation(model.handoff.requests.current())
            } catch (_: RuntimeException) {
                model.embeddedPageOpen = false
                model.pageUnavailable(location.request.id)
            }
        }
    }

    private fun renderConfirmation(request: SetupSnapshot?) {
        if (request?.phase != SetupPhase.CONFIRMATION) {
            confirmation?.dismiss()
            confirmation = null
            confirmationId = null
            return
        }
        if (confirmationId == request.id) return
        confirmation?.dismiss()
        confirmationId = request.id
        confirmation = AlertDialog.Builder(this)
            .setTitle(R.string.native_setup_confirmation)
            .setMessage("${model.selection.value?.account?.username}\n\n" + getString(
                if (request.source == SetupSource.EMBEDDED) R.string.confirm_embedded_setup else R.string.confirm_browser_setup))
            .setPositiveButton(R.string.continue_setup) { _, _ -> model.confirmSetup(request.id) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> model.handoff.requests.cancel(request.id) }
            .setOnCancelListener { model.handoff.requests.cancel(request.id) }
            .create().also { it.showSecurely() }
        updateButtons()
    }

    private fun closeEmbeddedPage() {
        embeddedPage?.dispose()
        embeddedPage = null
        model.embeddedPageOpen = false
    }

    override fun onDestroy() {
        deletion?.dismiss()
        portalApproval?.dismiss()
        portalUi.dispose()
        portalPage?.dispose()
        portalPage = null
        confirmation?.dismiss()
        confirmation = null
        // Recreation disposes only UI; native session/operation lifetime is application-owned.
        embeddedPage?.dispose()
        embeddedPage = null
        super.onDestroy()
    }

    private fun showPermissionStatus() {
        val manager = getSystemService(NotificationManager::class.java)
        val permitted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val channelEnabled = Build.VERSION.SDK_INT < 26 ||
            manager.getNotificationChannel("mfa_requests")?.importance != NotificationManager.IMPORTANCE_NONE
        val visible = permitted && manager.areNotificationsEnabled() && channelEnabled
        binding.permissionStatus.text = if (visible)
            "Visible notifications enabled. Delivery is not guaranteed."
        else "Visible notifications disabled. This does not mean token acquisition or all data delivery failed."
        binding.requestPermission.visibility =
            if (Build.VERSION.SDK_INT >= 33 && !permitted) View.VISIBLE else View.GONE
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) showPermissionStatus()
    }

    private fun clearActivationInputs() {
        binding.qrInput.text.clear()
        binding.codeInput.text.clear()
        binding.urlInput.text.clear()
    }

    private fun clearNumberInputs(group: LinearLayout) {
        for (index in 0 until group.childCount) {
            when (val child = group.getChildAt(index)) {
                is EditText -> child.text.clear()
                is LinearLayout -> clearNumberInputs(child)
            }
        }
    }
}
