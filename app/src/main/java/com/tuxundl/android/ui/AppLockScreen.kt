package com.tuxundl.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.tuxundl.android.BuildConfig
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.util.AppLock
import com.tuxundl.android.util.AppLockManager
import com.tuxundl.android.util.BiometricUnlock
import com.tuxundl.android.util.Haptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Full-screen unlock gate (1.5.0), in the app's own design language:
 * mascot, themed colours and the shared pattern / PIN widgets. A
 * wrong attempt buzzes, shakes the input and explains itself; the
 * right one lets [AppLockManager] stand down and finishes the host
 * activity. Nothing behind this screen is composed until it opens.
 */
@Composable
fun AppLockScreen(
    type: Int,
    onUnlocked: () -> Unit,
) {
    val context = LocalContext.current
    val uiStore = remember { UiStore(context) }
    val scope = rememberCoroutineScope()
    val style = animStyle()

    var error by remember { mutableStateOf(false) }
    var errorTick by remember { mutableStateOf(0) }

    // #129: shown in the prompt slot when biometric unlock needs
    // the secret first — no binding yet, or the fingerprint set
    // changed and killed the bound key. Null in the normal case.
    var biometricNotice by remember { mutableStateOf<Int?>(null) }

    // Failed-attempt cooldown (1.7.26, audit #15): persisted in
    // UiStore, so it is already running when this screen opens
    // after a restart. While it runs, secret entry is disabled and
    // the prompt slot counts the seconds down. Biometric unlock
    // stays available throughout — it is not guessable online and
    // the system rate-limits it itself.
    var cooldownSeconds by remember {
        mutableStateOf(AppLock.cooldownRemainingSeconds(uiStore))
    }
    val coolingDown = cooldownSeconds > 0

    LaunchedEffect(cooldownSeconds) {
        if (cooldownSeconds > 0) {
            delay(250)
            cooldownSeconds = AppLock.cooldownRemainingSeconds(uiStore)
        }
    }
    var pin by remember { mutableStateOf("") }

    // #143: the set PIN's length (0 = not recorded yet, for locks
    // set before lengths were kept). A wrong guess that reaches
    // this length gets the normal fail feedback immediately.
    val storedPinLength = remember { AppLock.pinLength(context) }
    var password by remember { mutableStateOf("") }
    var patternReset by remember { mutableStateOf(0) }

    // TV pattern fallback: dot-by-dot selection for a pattern
    // lock carried onto a television, where dragging is
    // impossible. Same dots, same order, same secret encoding —
    // nobody with an existing pattern lock is locked out.
    var patternDots by remember { mutableStateOf<List<Int>>(emptyList()) }

    // TV initial focus: land the D-pad on the first pattern dot /
    // PIN key so the remote starts on the pad, not nowhere.
    val padFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (BuildConfig.IS_TV && type != AppLock.TYPE_PASSWORD) {
            runCatching { padFocusRequester.requestFocus() }
        }
    }

    val shake = remember { Animatable(0f) }

    LaunchedEffect(errorTick) {
        if (errorTick == 0) return@LaunchedEffect
        shake.snapTo(0f)
        shake.animateTo(-12f, tween(durationMillis = 50))
        shake.animateTo(12f, tween(durationMillis = 70))
        shake.animateTo(-7f, tween(durationMillis = 60))
        shake.animateTo(0f, tween(durationMillis = 50))
    }

    fun success(fromSecret: Boolean) {
        if (fromSecret &&
            BiometricUnlock.shouldOffer(context, uiStore)
        ) {
            // #129: a correct secret is what (re)creates the
            // biometric binding — first bind after the upgrade
            // and rebind after a fingerprint-set change both
            // happen here, never silently before the secret.
            BiometricUnlock.bindAfterSecret()
        }
        AppLock.recordSuccess(uiStore)
        Haptics.buzz(context, uiStore, Haptics.Kind.Success)
        AppLockManager.onUnlocked()
        onUnlocked()
    }

    fun fail(countFailure: Boolean = true) {
        if (countFailure) {
            cooldownSeconds = AppLock.recordFailure(uiStore)
        }
        Haptics.buzz(context, uiStore, Haptics.Kind.Disconnect)
        error = true
        errorTick++
        scope.launch {
            delay(500)
            error = false
            pin = ""
            password = ""
            patternDots = emptyList()
            patternReset++
        }
    }

    fun trySecret(secret: String) {
        if (coolingDown) return
        if (AppLock.verify(uiStore, secret)) {
            success(fromSecret = true)
        } else {
            fail()
        }
    }

    // Biometric unlock (1.6.1): offered only when the user left it
    // on and the device has a strong biometric enrolled. It is one
    // more door into the same room — a successful biometric counts
    // exactly like the right secret, and every failure or dismissal
    // simply leaves the secret entry standing.
    //
    // #129: the prompt carries a CryptoObject over a Keystore key
    // that dies when the enrolled fingerprint/face set changes,
    // so a newly enrolled finger cannot open this lock. No key
    // yet (just upgraded, or the toggle was just switched on) or
    // a dead key both mean: secret once, which rebinds in
    // success(fromSecret = true) — nobody gets locked out.
    val biometricOffered = remember {
        BiometricUnlock.shouldOffer(context, uiStore)
    }
    val biometricTitle = stringResource(R.string.app_lock_biometric_prompt_title)
    val biometricSubtitle =
        stringResource(R.string.app_lock_biometric_prompt_subtitle)
    val biometricNegative = stringResource(R.string.app_lock_biometric_negative)

    fun launchBiometric() {
        val activity = context as? FragmentActivity ?: return

        when (BiometricUnlock.bindState()) {
            BiometricUnlock.BindState.NeedsFirstBind -> {
                biometricNotice =
                    R.string.app_lock_biometric_first_bind
                return
            }

            BiometricUnlock.BindState.NeedsRebind -> {
                biometricNotice = R.string.app_lock_biometric_rebind
                return
            }

            BiometricUnlock.BindState.Unavailable -> return

            BiometricUnlock.BindState.Ready -> Unit
        }
        val cipher = BiometricUnlock.prepareCipher()
        if (cipher == null) {
            biometricNotice = R.string.app_lock_biometric_rebind
            return
        }

        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(
                    result: BiometricPrompt.AuthenticationResult,
                ) {
                    // Prove the bound key really works, not just
                    // that a biometric matched: the cipher only
                    // runs if the key survived enrollment changes.
                    val usable = runCatching {
                        result.cryptoObject?.cipher
                            ?.doFinal(byteArrayOf(1))
                    }.isSuccess
                    if (usable) {
                        success(fromSecret = false)
                    } else {
                        biometricNotice =
                            R.string.app_lock_biometric_rebind
                    }
                }

                override fun onAuthenticationError(
                    errorCode: Int,
                    errString: CharSequence,
                ) = Unit

                override fun onAuthenticationFailed() = Unit
            },
        )

        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(biometricTitle)
                .setSubtitle(biometricSubtitle)
                .setNegativeButtonText(biometricNegative)
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG,
                )
                .build(),
            BiometricPrompt.CryptoObject(cipher),
        )
    }

    LaunchedEffect(Unit) {
        if (biometricOffered) launchBiometric()
    }

    val promptRes = when (type) {
        AppLock.TYPE_PATTERN -> R.string.app_lock_prompt_pattern
        AppLock.TYPE_PASSWORD -> R.string.app_lock_prompt_password
        else -> R.string.app_lock_prompt_pin
    }

    // #144: scrollable, so landscape / small screens can still
    // reach the pattern pad and PIN keys. The min-height column
    // with centred arrangement keeps the exact centred layout on
    // screens tall enough not to scroll.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .tuxunPageEnter()
                .overscrollVerticalScroll()
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Mascot(size = 84.dp, animated = false)
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.app_lock_locked_title),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Prompt and error share one slot so the layout never jumps.
            AnimatedContent(
                targetState = when {
                    coolingDown -> 2
                    error -> 1
                    biometricNotice != null -> 3
                    else -> 0
                },
                transitionSpec = {
                    fadeIn(tuxunFadeSpec(style, entering = true)) togetherWith
                        fadeOut(tuxunFadeSpec(style, entering = false))
                },
                label = "lockPrompt",
            ) { promptState ->
                Text(
                    text = when (promptState) {
                        2 -> stringResource(
                            R.string.app_lock_cooldown,
                            cooldownSeconds,
                        )
                        1 -> stringResource(R.string.app_lock_wrong)
                        3 -> stringResource(
                            biometricNotice ?: promptRes,
                        )
                        else -> stringResource(promptRes)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (promptState == 1 || promptState == 2) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            Spacer(modifier = Modifier.height(28.dp))

            Column(
                modifier = Modifier.offset {
                    IntOffset(shake.value.roundToInt(), 0)
                },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                when (type) {
                    AppLock.TYPE_PATTERN -> {
                        if (BuildConfig.IS_TV) {
                            RemotePatternPad(
                                selected = patternDots,
                                onDot = { dot ->
                                    if (!coolingDown) {
                                        val next = patternSelectionWithLeap(
                                            patternDots,
                                            dot,
                                        )
                                        if (next != patternDots) {
                                            patternDots = next
                                            Haptics.buzz(
                                                context,
                                                uiStore,
                                                Haptics.Kind.Tap,
                                            )
                                        }
                                    }
                                },
                                error = error,
                                enabled = !coolingDown,
                                firstDotFocusRequester = padFocusRequester,
                            )
                            Row(
                                horizontalArrangement =
                                    Arrangement.spacedBy(12.dp),
                                verticalAlignment =
                                    Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (patternDots.isNotEmpty()) {
                                            patternDots =
                                                patternDots.dropLast(1)
                                        }
                                    },
                                    enabled = !coolingDown &&
                                        patternDots.isNotEmpty(),
                                ) {
                                    Text(text = "⌫")
                                }
                                Button(
                                    onClick = {
                                        if (patternDots.size >= 4) {
                                            trySecret(
                                                patternDots
                                                    .joinToString(","),
                                            )
                                        } else {
                                            fail(countFailure = false)
                                        }
                                    },
                                    enabled = !coolingDown &&
                                        patternDots.size >= 4,
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.app_lock_unlock,
                                        ),
                                    )
                                }
                            }
                        } else {
                        PatternPad(
                            onPatternComplete = { dots ->
                                if (coolingDown) return@PatternPad
                                if (dots.size >= 4) {
                                    trySecret(dots.joinToString(","))
                                } else {
                                    // Too short to be a secret at all:
                                    // shake, but do not count it.
                                    fail(countFailure = false)
                                }
                            },
                            onDotAdded = {
                                Haptics.buzz(context, uiStore, Haptics.Kind.Tap)
                            },
                            error = error,
                            resetSignal = patternReset,
                            enabled = !coolingDown,
                            modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth(),
                        )
                        }
                    }

                    AppLock.TYPE_PASSWORD -> {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            enabled = !coolingDown,
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    if (password.isNotEmpty()) trySecret(password)
                                },
                            ),
                            modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth(),
                        )
                        Button(
                            enabled = !coolingDown,
                            onClick = {
                                if (password.isNotEmpty()) trySecret(password)
                            },
                        ) {
                            Text(text = stringResource(R.string.app_lock_unlock))
                        }
                    }

                    else -> {
                        PinDots(count = pin.length, error = error)
                        PinPad(
                            enabled = !coolingDown,
                            firstKeyFocusRequester = padFocusRequester,
                            onDigit = { digit ->
                                if (pin.length >= 6 || error || coolingDown) {
                                    return@PinPad
                                }

                                val next = pin + digit.toString()
                                pin = next
                                Haptics.buzz(context, uiStore, Haptics.Kind.Tap)

                                // Codes are 4–6 digits: check every
                                // length from 4 up, so the right code
                                // opens the moment it is complete.
                                if (next.length >= 4) {
                                    if (AppLock.verify(uiStore, next)) {
                                        // #143: heal locks set before
                                        // the length was recorded.
                                        AppLock.recordPinLength(
                                            context,
                                            next.length,
                                        )
                                        success(fromSecret = true)
                                    } else if (next.length == 6 ||
                                        next.length == storedPinLength
                                    ) {
                                        // #143: a finished guess at the
                                        // set length shakes and explains
                                        // itself, like a wrong 6-digit
                                        // guess always did.
                                        fail()
                                    } else {
                                        // A wrong check at 4–5 digits is
                                        // a finished guess of a PIN that
                                        // long; count it now, or a short
                                        // PIN could be guessed forever by
                                        // backspacing before the sixth
                                        // digit. A correct longer PIN
                                        // still opens and clears the
                                        // count on success.
                                        cooldownSeconds =
                                            AppLock.recordFailure(uiStore)
                                        if (cooldownSeconds > 0) {
                                            pin = ""
                                        }
                                    }
                                }
                            },
                            onBackspace = {
                                if (coolingDown) return@PinPad
                                if (pin.isNotEmpty()) {
                                    pin = pin.dropLast(1)
                                    Haptics.buzz(context, uiStore, Haptics.Kind.Tap)
                                }
                            },
                        )
                    }
                }
            }

            if (biometricOffered) {
                Spacer(modifier = Modifier.height(20.dp))
                TextButton(onClick = { launchBiometric() }) {
                    Text(text = stringResource(R.string.app_lock_use_biometric))
                }
            }
        }
    }
}
