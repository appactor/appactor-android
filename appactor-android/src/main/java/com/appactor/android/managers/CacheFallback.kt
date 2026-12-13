package com.appactor.android.managers

import com.appactor.android.backend.client.AppActorBackendException
import com.appactor.android.backend.client.AppActorResponseSignatureVerifier
import java.io.IOException

internal fun shouldFallbackToCache(throwable: Throwable): Boolean = when (throwable) {
    is AppActorBackendException.Http -> !throwable.signatureVerified ||
        throwable.statusCode in 500..599 || throwable.statusCode in listOf(304, 408, 429)
    is AppActorBackendException.Signature ->
        throwable.result == AppActorResponseSignatureVerifier.VerificationResult.TimestampOutOfRange
    is AppActorBackendException.Network, is IOException -> true
    else -> false
}
