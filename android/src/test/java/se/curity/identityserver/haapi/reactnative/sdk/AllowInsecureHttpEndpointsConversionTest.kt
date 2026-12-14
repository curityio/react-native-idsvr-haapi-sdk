//
// Copyright (C) 2026 Curity AB. All rights reserved.
//
// The contents of this file are the property of Curity AB.
// You may not copy or use this file, in either source code
// or executable form, except in compliance with terms
// set by Curity AB.
//
// For further information, please contact Curity AB.
//
package se.curity.identityserver.haapi.reactnative.sdk

import android.content.Context
import android.util.Log
import expo.modules.kotlin.runtime.Runtime
import expo.modules.kotlin.types.ConverterContext
import expo.modules.kotlin.types.TypeConverterProviderImpl
import expo.modules.kotlin.types.descriptors.typeDescriptorOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import se.curity.identityserver.haapi.reactnative.sdk.configurations.HttpUrlConnectionProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNHaapiConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNHttpURLConnectionProvider

/** Serves a custom HTTP connection provider, for the configuration branch that uses one. */
private class CustomConnectionResolver : Resolver<RNHttpURLConnectionProvider> {
    override fun resolve(key: String): RNHttpURLConnectionProvider? =
        RNHttpURLConnectionProvider { url -> url.openConnection() as java.net.HttpURLConnection }
            .takeIf { key == HttpUrlConnectionProviderOption.CUSTOM.value }
}

/** Expo's record conversion reads neither member for a map of plain values. */
private val recordConverterContext =
    object : ConverterContext {
        override val applicationContext: Context
            get() = error("record conversion of plain values does not read the application context")
        override val runtime: Runtime? = null
    }

/** Converts [values] the way Expo converts the JS configuration object into the record. */
private fun convertWithExpo(values: Map<String, Any?>): RNHaapiConfigurationRecord =
    TypeConverterProviderImpl
        .obtainTypeConverter(typeDescriptorOf<RNHaapiConfigurationRecord>())
        .convert(values, recordConverterContext) as RNHaapiConfigurationRecord

/** The failure Expo reports for [values], or `null` when they convert. */
private fun conversionFailure(values: Map<String, Any?>): Throwable? =
    runCatching { convertWithExpo(values) }.exceptionOrNull()

class AllowInsecureHttpEndpointsConversionTest {
    private val context = mockk<Context>(relaxed = true)

    // Expo's record converter logs a warning through android.util.Log, which the JVM's Android stubs don't
    // implement; without this every conversion fails with "not mocked", whatever the input.
    @Before
    fun stubAndroidLog() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
    }

    @After
    fun restoreAndroidLog() {
        unmockkStatic(Log::class)
    }

    private fun configWith(
        httpProvider: HttpUrlConnectionProviderOption,
        allowInsecureHttpEndpoints: Boolean?,
    ) = RNHaapiConfigurationRecord().apply {
        baseUrl = "https://idsvr.example"
        tokenEndpointUrl = "https://idsvr.example/token"
        authorizationEndpointUrl = "https://idsvr.example/authorize"
        androidConfig.clientId = "client"
        androidConfig.appRedirect = "app://callback"
        androidConfig.httpUrlConnectionProviderOption = httpProvider
        allowInsecureHttpEndpoints?.let { this.allowInsecureHttpEndpoints = it }
    }

    @Test
    fun theOptInReachesTheNativeConfigurationWithEitherConnectionProvider() {
        NativeRegistry.shared.replaceResolver(RNHttpURLConnectionProvider::class.java, CustomConnectionResolver())
        HttpUrlConnectionProviderOption.entries.forEach { provider ->
            val expected = mapOf(true to true, false to false, null to false)
            expected.forEach { (optIn, native) ->
                val configuration = configWith(provider, optIn).toHaapiConfiguration(context)

                assertEquals("$provider, opt-in $optIn", native, configuration.allowInsecureHttpEndpoints)
            }
        }
    }

    @Test
    fun aRecordLeavesTheOptInOff() {
        assertFalse(RNHaapiConfigurationRecord().allowInsecureHttpEndpoints)
    }

    @Test
    fun theLoggedConfigurationShowsTheOptIn() {
        val logged = JSONObject(configWith(HttpUrlConnectionProviderOption.DEFAULT, true).toString())

        assertTrue(logged.getBoolean("allowInsecureHttpEndpoints"))
    }

    @Test
    fun expoConvertsABooleanOptIn() {
        val record =
            convertWithExpo(mapOf("baseUrl" to "https://idsvr.example", "allowInsecureHttpEndpoints" to true))

        assertTrue(record.allowInsecureHttpEndpoints)
    }

    // A hand-built configuration object can carry any JS value: a string must fail initialization exactly as a
    // string isAutoRedirect does, never read as true.
    @Test
    fun expoRejectsAStringOptInAsItRejectsAStringIsAutoRedirect() {
        // The converter works here: a boolean isAutoRedirect converts, so the failures below are about the values.
        assertFalse(convertWithExpo(mapOf("isAutoRedirect" to false)).isAutoRedirect)

        val autoRedirect = conversionFailure(mapOf("isAutoRedirect" to "true"))
        val optIn = conversionFailure(mapOf("allowInsecureHttpEndpoints" to "true"))

        assertNotNull("a string isAutoRedirect converts", autoRedirect)
        assertNotNull("a string allowInsecureHttpEndpoints converts", optIn)
        assertEquals(autoRedirect!!.javaClass, optIn!!.javaClass)
        assertEquals(
            autoRedirect.message?.replace("isAutoRedirect", "allowInsecureHttpEndpoints"),
            optIn.message,
        )
    }
}
