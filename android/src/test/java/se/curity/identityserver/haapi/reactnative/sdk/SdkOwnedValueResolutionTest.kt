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
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidDcrConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBindingConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.ApplicationContextOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.KeyPairAlgorithmConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNDpopKeyPolicy
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNHaapiConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.TokenBindingKind
import se.curity.identityserver.haapi.reactnative.sdk.internal.ApplicationContextResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNHttpURLConnectionProvider
import se.curity.identityserver.haapi.reactnative.sdk.internal.StorageResolver
import java.net.HttpURLConnection

private const val DEFAULT_KEY = "default"

/** An in-memory [RNStorage] whose entries the test can read back. */
private class RecordingStorage : RNStorage {
    val values = mutableMapOf<String, String>()

    override fun delete(key: String) {
        values.remove(key)
    }

    override fun get(key: String): String? = values[key]

    override fun getAll(): Map<String, String> = values.toMap()

    override fun set(
        value: String,
        key: String,
    ) {
        values[key] = value
    }
}

/*
 * App resolvers answering the SDK-owned "default" key, one class per kind so each stays a single instance in the
 * shared registry; `active = false` makes them answer nothing once a test is done.
 */

private class AppDefaultClockResolver : Resolver<CurrentTimeMillisProvider> {
    var active = true
    val clock = CurrentTimeMillisProvider { 42L }

    override fun resolve(key: String): CurrentTimeMillisProvider? = clock.takeIf { active && key == DEFAULT_KEY }
}

private class AppDefaultContextResolver : Resolver<Context> {
    var active = true
    val context: Context = mockk()

    override fun resolve(key: String): Context? = context.takeIf { active && key == DEFAULT_KEY }
}

private class AppDefaultStorageResolver : Resolver<RNStorage> {
    var active = true
    val storage = RecordingStorage()

    override fun resolve(key: String): RNStorage? = storage.takeIf { active && key == DEFAULT_KEY }
}

private class AppDefaultHttpResolver : Resolver<RNHttpURLConnectionProvider> {
    var active = true
    var asked = 0
    val provider = RNHttpURLConnectionProvider { it.openConnection() as HttpURLConnection }

    override fun resolve(key: String): RNHttpURLConnectionProvider? {
        if (!active) return null
        asked++
        return provider.takeIf { key == DEFAULT_KEY }
    }
}

/**
 * The values the SDK owns — the default clock, application context, storage and HTTP connection provider — come
 * from the SDK even when an app resolver on the shared registry answers their key.
 */
class SdkOwnedValueResolutionTest {
    private val appClock = AppDefaultClockResolver()
    private val appContext = AppDefaultContextResolver()
    private val appStorage = AppDefaultStorageResolver()
    private val appHttp = AppDefaultHttpResolver()
    private val sdkContext: Context = mockk(relaxed = true)
    private val sdkStorage = RecordingStorage()
    private var previousContextResolver: Resolver<*>? = null
    private var previousStorageResolver: Resolver<*>? = null

    @Before
    fun setUp() {
        NativeRegistry.shared.replaceResolver(CurrentTimeMillisProvider::class.java, appClock)
        NativeRegistry.shared.replaceResolver(Context::class.java, appContext)
        NativeRegistry.shared.replaceResolver(RNStorage::class.java, appStorage)
        NativeRegistry.shared.replaceResolver(RNHttpURLConnectionProvider::class.java, appHttp)
        previousContextResolver =
            NativeRegistry.shared.provideSdkResolver(Context::class.java, ApplicationContextResolver(sdkContext))
        previousStorageResolver =
            NativeRegistry.shared.provideSdkResolver(RNStorage::class.java, StorageResolver(warn = {}) { sdkStorage })
    }

    @After
    fun tearDown() {
        appClock.active = false
        appContext.active = false
        appStorage.active = false
        appHttp.active = false
        restore(Context::class.java, previousContextResolver)
        restore(RNStorage::class.java, previousStorageResolver)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> restore(
        type: Class<T>,
        previous: Resolver<*>?,
    ) {
        val nothing =
            object : Resolver<T> {
                override fun resolve(key: String): T? = null
            }
        NativeRegistry.shared.provideSdkResolver(type, (previous ?: nothing) as Resolver<T>)
    }

    private fun config() =
        RNHaapiConfigurationRecord().apply {
            baseUrl = "https://idsvr.example"
            tokenEndpointUrl = "https://idsvr.example/token"
            authorizationEndpointUrl = "https://idsvr.example/authorize"
            androidConfig.clientId = "client"
            androidConfig.appRedirect = "app://callback"
        }

    @Test
    fun theDefaultClockIsTheSdksEvenWhenAnAppResolverAnswersIt() {
        val configuration = config().toHaapiConfiguration(mockk(relaxed = true))

        assertNotEquals(42L, configuration.currentTimeMillisProvider())
    }

    @Test
    fun theDefaultDcrContextIsTheSdksEvenWhenAnAppResolverAnswersIt() {
        val dcr =
            AndroidDcrConfigurationRecord()
                .apply {
                    templateClientId = "template"
                    clientRegistrationEndpointUrl = "https://idsvr.example/register"
                    contextOption = ApplicationContextOption.DEFAULT
                }.toDcrConfiguration(NativeRegistry.shared)

        assertSame(sdkContext, dcr.context)
    }

    @Test
    fun theDefaultStorageIsTheSdksEvenWhenAnAppResolverAnswersIt() {
        val binding =
            AndroidTokenBindingConfigurationRecord()
                .apply {
                    kind = TokenBindingKind.BOUND
                    keyType = RNDpopKeyPolicy.AUTO
                    keyPairAlgorithmConfiguration =
                        KeyPairAlgorithmConfigurationRecord().apply { jwtAlgorithm = "ES256" }
                    storageOption = StorageOption.DEFAULT
                }.toNativeTokenBinding(mockk(relaxed = true)) { 0L }

        binding!!.storage.set("value", "entry")

        assertEquals("value", sdkStorage.values["entry"])
        assertNull(appStorage.storage.values["entry"])
    }

    // The SDK supplies the default HTTP connection provider itself; an app resolver for its key is not consulted.
    @Test
    fun theDefaultHttpProviderNeverAsksAnAppResolver() {
        config().toHaapiConfiguration(mockk(relaxed = true))

        assertEquals(0, appHttp.asked)
    }
}
