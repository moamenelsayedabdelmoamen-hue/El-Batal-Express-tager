package com.example.db

import java.io.IOException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionVerificationErrorDiagnosticsTest {

    @Test
    fun executionExceptionReportsUnderlyingNetworkError() {
        val wrapped = ExecutionException(CompletionException(IOException("offline")))

        assertEquals("NETWORK_ERROR", subscriptionVerificationErrorCode(wrapped))
    }

    @Test
    fun executionExceptionReportsUnderlyingInvalidResponse() {
        val wrapped = ExecutionException(IllegalStateException("invalid callable response"))

        assertEquals("INVALID_RESPONSE", subscriptionVerificationErrorCode(wrapped))
    }

    @Test
    fun unwrappedErrorDoesNotLoopOnSelfReferencingCause() {
        val error = IllegalStateException("invalid response")

        assertEquals(error, unwrapSubscriptionVerificationError(error))
    }
}
