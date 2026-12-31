package com.example

import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Regression coverage for the typed Navigation Compose routes.
 *
 * These routes are serialized by Navigation when the NavHost is created and
 * when a typed destination is restored from the back stack.
 */
class TypedNavigationSerializationTest {

    @Test
    fun everyTypedNavigationRouteHasAGeneratedSerializer() {
        val serializers = listOf(
            serializer<LoginRoute>(),
            serializer<HomeRoute>(),
            serializer<RegisterRoute>(),
            serializer<RegistrationSuccessRoute>(),
            serializer<SubscriptionRoute>(),
            serializer<PaymentsRoute>(),
            serializer<MerchantInboxRoute>(),
            serializer<VodafoneCashPaymentRoute>(),
            serializer<RestaurantDashboardRoute>(),
            serializer<CaptainDashboardRoute>(),
            serializer<RestaurantDetailsRoute>(),
            serializer<OrderCourierRoute>(),
            serializer<OrderHistoryRoute>(),
            serializer<EditOrderRoute>()
        )

        assertEquals(14, serializers.size)
        serializers.forEach { serializer ->
            assertNotNull(serializer.descriptor.serialName)
        }
    }
}
