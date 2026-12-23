package com.tuxundl.android.design.util

import com.tuxundl.android.common.util.PatternFileName
import com.tuxundl.android.core.Clash

typealias Validator = (String) -> Boolean

val ValidatorAcceptAll: Validator = {
    true
}

val ValidatorFileName: Validator = {
    PatternFileName.matches(it) && it.isNotBlank()
}

val ValidatorNotBlank: Validator = {
    it.isNotBlank()
}

// content:// is genuinely supported end to end (the service's
// scheme check accepts it and the core fetches it through
// OpenContent), and the error text has always promised it in
// Chinese — the validator was the one place that refused it
// (1.7.50). Keep the three in agreement.
val ValidatorHttpUrl: Validator = {
    it.startsWith("https://", ignoreCase = true) ||
        it.startsWith("http://", ignoreCase = true) ||
        it.startsWith("content://", ignoreCase = true)
}

val ValidatorAutoUpdateInterval: Validator = {
    it.isEmpty() || (it.toLongOrNull() ?: 0) >= 15
}

val ValidatorAgeSecretKey: Validator = {
    it.isEmpty() || Clash.veritySecretKeys(it)
}