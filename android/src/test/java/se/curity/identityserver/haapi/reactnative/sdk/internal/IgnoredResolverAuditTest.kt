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
package se.curity.identityserver.haapi.reactnative.sdk.internal

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import se.curity.identityserver.haapi.reactnative.sdk.CurrentTimeMillisProvider
import se.curity.identityserver.haapi.reactnative.sdk.NativeRegistry
import se.curity.identityserver.haapi.reactnative.sdk.RNStorage
import se.curity.identityserver.haapi.reactnative.sdk.Resolver
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidDcrConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBindingConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBoundConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.ApplicationContextOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.CurrentTimeMillisProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.HttpUrlConnectionProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNHaapiConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.TokenBindingKind
import java.net.HttpURLConnection
import java.security.KeyStore

private const val SECRET_VALUE = "s3cr3t-value"
private const val SECRET_FAILURE = "s3cr3t-failure"

/** An app resolver that answers [value] for the SDK-owned `"default"` key, whatever kind is looked up. */
private class DefaultKeyResolver<T : Any>(
    private val value: T,
) : Resolver<T> {
    override fun resolve(key: String): T? = value.takeIf { key == "default" }
}

/** A second app resolver class, so two conflicting resolvers can be told apart by type. */
private class AnotherDefaultKeyResolver<T : Any>(
    private val value: T,
) : Resolver<T> {
    override fun resolve(key: String): T? = value.takeIf { key == "default" }
}

/** Breaks the resolver contract: it throws for every key, with a message that must never be logged. */
private class FailingResolver : Resolver<Any> {
    override fun resolve(key: String): Any? = throw IllegalStateException(SECRET_FAILURE)
}

/** A key-store resolver that throws for every key it doesn't know, as some do. */
private class ThrowingKeyStoreResolver : Resolver<KeyStore> {
    override fun resolve(key: String): KeyStore? = throw IllegalStateException(SECRET_FAILURE)
}

/** A storage whose description carries a value that must never be logged. */
private class SecretStorage : RNStorage {
    override fun delete(key: String) = Unit

    override fun get(key: String): String? = null

    override fun getAll(): Map<String, String> = emptyMap()

    override fun set(
        value: String,
        key: String,
    ) = Unit

    override fun toString(): String = SECRET_VALUE
}

private fun answered(
    resolver: Class<*>,
    field: String,
) = "NativeRegistry: ${resolver.name} answers 'default' for $field, a value the SDK always supplies itself; " +
    "the SDK uses its own. To use your resolver, have it answer 'custom' and select Custom for $field."

private fun threw(
    resolver: Class<*>,
    failure: Class<*>,
    field: String,
) = "NativeRegistry: ${resolver.name} threw ${failure.name} when asked for 'default' ($field); " +
    "the SDK uses its own and continues. A resolver should return null for keys it doesn't serve."

private const val CLOCK = "androidConfig.currentTimeMillisProviderOption"
private const val HTTP = "androidConfig.httpUrlConnectionProviderOption"
private const val STORAGE = "androidConfig.tokenBindingConfiguration.storageOption"
private const val CONTEXT = "androidConfig.dcrConfiguration.contextOption"

class IgnoredResolverAuditTest {
    private val registry = NativeRegistry.withSdkDefaults()

    private fun config() = RNHaapiConfigurationRecord()

    private fun boundToStorage(option: StorageOption) =
        config().apply {
            androidConfig.tokenBindingConfiguration =
                AndroidTokenBindingConfigurationRecord().apply {
                    kind = TokenBindingKind.BOUND
                    storageOption = option
                }
        }

    private fun dcr(option: ApplicationContextOption) =
        AndroidDcrConfigurationRecord().apply {
            templateClientId = "template"
            clientRegistrationEndpointUrl = "https://idsvr.example/register"
            contextOption = option
        }

    private fun withDcrContext(option: ApplicationContextOption) =
        config().apply { androidConfig.dcrConfiguration = dcr(option) }

    private fun httpProvider() = RNHttpURLConnectionProvider { it.openConnection() as HttpURLConnection }

    private fun warnings(config: RNHaapiConfigurationRecord) = ignoredResolverWarnings(config, registry)

    @Test
    fun anAppResolverAnsweringTheDefaultClockIsReported() {
        registry.addResolver(
            CurrentTimeMillisProvider::class.java,
            DefaultKeyResolver(CurrentTimeMillisProvider { 42L }),
        )

        assertEquals(
            listOf(
                "NativeRegistry: se.curity.identityserver.haapi.reactnative.sdk.internal.DefaultKeyResolver answers " +
                    "'default' for androidConfig.currentTimeMillisProviderOption, a value the SDK always supplies " +
                    "itself; the SDK uses its own. To use your resolver, have it answer 'custom' and select Custom " +
                    "for androidConfig.currentTimeMillisProviderOption.",
            ),
            warnings(config()),
        )
    }

    // The deprecated registration is asked about every value the configuration uses, so it is reported too.
    @Suppress("DEPRECATION")
    @Test
    fun aResolverRegisteredWithoutAKindIsReported() {
        registry.addResolver(DefaultKeyResolver(CurrentTimeMillisProvider { 42L }))

        assertEquals(listOf(answered(DefaultKeyResolver::class.java, CLOCK)), warnings(config()))
    }

    @Test
    fun anAppResolverAnsweringTheDefaultHttpProviderIsReported() {
        registry.addResolver(RNHttpURLConnectionProvider::class.java, DefaultKeyResolver(httpProvider()))

        assertEquals(listOf(answered(DefaultKeyResolver::class.java, HTTP)), warnings(config()))
    }

    @Test
    fun anAppResolverAnsweringTheDefaultStorageIsReportedWhenTheBindingUsesIt() {
        registry.addResolver(RNStorage::class.java, DefaultKeyResolver(SecretStorage()))

        assertEquals(
            listOf(answered(DefaultKeyResolver::class.java, STORAGE)),
            warnings(boundToStorage(StorageOption.DEFAULT)),
        )
    }

    @Test
    fun anAppResolverAnsweringTheDefaultContextIsReportedWhenDcrUsesIt() {
        registry.addResolver(Context::class.java, DefaultKeyResolver(mockk<Context>()))

        assertEquals(
            listOf(answered(DefaultKeyResolver::class.java, CONTEXT)),
            warnings(withDcrContext(ApplicationContextOption.DEFAULT)),
        )
    }

    @Test
    fun nothingIsReportedForValuesSetToCustom() {
        registry.addResolver(
            CurrentTimeMillisProvider::class.java,
            DefaultKeyResolver(CurrentTimeMillisProvider { 42L }),
        )
        registry.addResolver(RNHttpURLConnectionProvider::class.java, DefaultKeyResolver(httpProvider()))
        registry.addResolver(RNStorage::class.java, DefaultKeyResolver(SecretStorage()))
        registry.addResolver(Context::class.java, DefaultKeyResolver(mockk<Context>()))
        val config =
            boundToStorage(StorageOption.CUSTOM).apply {
                androidConfig.currentTimeMillisProviderOption = CurrentTimeMillisProviderOption.CUSTOM
                androidConfig.httpUrlConnectionProviderOption = HttpUrlConnectionProviderOption.CUSTOM
                androidConfig.dcrConfiguration = dcr(ApplicationContextOption.CUSTOM)
            }

        assertEquals(emptyList<String>(), warnings(config))
    }

    @Test
    fun nothingIsReportedWithoutAConflictingResolver() {
        assertEquals(emptyList<String>(), warnings(boundToStorage(StorageOption.DEFAULT)))
    }

    @Test
    fun anUnboundConfigurationDoesNotUseTheDefaultStorage() {
        registry.addResolver(RNStorage::class.java, DefaultKeyResolver(SecretStorage()))

        assertEquals(emptyList<String>(), warnings(config()))
    }

    @Test
    fun withoutDcrTheDefaultContextIsNotUsed() {
        registry.addResolver(Context::class.java, DefaultKeyResolver(mockk<Context>()))

        assertEquals(emptyList<String>(), warnings(config()))
    }

    // A resolver that throws is reported by type only, for every SDK-owned value the configuration uses.
    @Test
    fun aThrowingResolverIsReportedByTypeOnly() {
        registry.addResolver(Any::class.java, FailingResolver())

        val warnings = warnings(config())

        assertEquals(
            listOf(
                threw(FailingResolver::class.java, IllegalStateException::class.java, CLOCK),
                threw(FailingResolver::class.java, IllegalStateException::class.java, HTTP),
            ),
            warnings,
        )
        assertFalse(warnings.any { it.contains(SECRET_FAILURE) })
    }

    @Test
    fun aResolvedValueNeverReachesAWarning() {
        val storage = SecretStorage()
        val context = mockk<Context> { every { this@mockk.toString() } returns SECRET_VALUE }
        registry.addResolver(RNStorage::class.java, DefaultKeyResolver(storage))
        registry.addResolver(Context::class.java, AnotherDefaultKeyResolver(context))
        val config =
            boundToStorage(StorageOption.DEFAULT).apply {
                androidConfig.dcrConfiguration = dcr(ApplicationContextOption.DEFAULT)
            }

        val warnings = warnings(config)

        assertEquals(2, warnings.size)
        assertFalse(warnings.any { it.contains(SECRET_VALUE) })
    }

    @Test
    fun eachConflictingResolverIsReported() {
        registry.addResolver(
            CurrentTimeMillisProvider::class.java,
            DefaultKeyResolver(CurrentTimeMillisProvider { 1L }),
        )
        registry.addResolver(
            CurrentTimeMillisProvider::class.java,
            AnotherDefaultKeyResolver(CurrentTimeMillisProvider { 2L }),
        )

        assertEquals(
            listOf(
                answered(AnotherDefaultKeyResolver::class.java, CLOCK),
                answered(DefaultKeyResolver::class.java, CLOCK),
            ),
            warnings(config()),
        )
    }

    // The build reports an invalid token-binding configuration; the audit skips that value and reports the rest.
    @Suppress("DEPRECATION")
    @Test
    fun anInvalidTokenBindingSkipsOnlyTheStorageCheck() {
        registry.addResolver(
            CurrentTimeMillisProvider::class.java,
            DefaultKeyResolver(CurrentTimeMillisProvider { 42L }),
        )
        val config =
            boundToStorage(StorageOption.DEFAULT).apply {
                androidConfig.tokenBoundConfiguration = AndroidTokenBoundConfigurationRecord()
            }

        assertEquals(listOf(answered(DefaultKeyResolver::class.java, CLOCK)), warnings(config))
    }

    // A configuration built without the factories can still carry the deprecated setting, which binds to the
    // default storage when it names none; the warning names the field the app set.
    @Suppress("DEPRECATION")
    @Test
    fun theDeprecatedTokenBindingSettingIsNamedWhenItSelectsTheDefaultStorage() {
        registry.addResolver(RNStorage::class.java, DefaultKeyResolver(SecretStorage()))
        val config = config().apply { androidConfig.tokenBoundConfiguration = AndroidTokenBoundConfigurationRecord() }

        assertEquals(
            listOf(answered(DefaultKeyResolver::class.java, "androidConfig.tokenBoundConfiguration.storageOption")),
            warnings(config),
        )
    }

    // Registered with its kind, a key-store resolver that throws on keys it doesn't know is never asked about
    // the clock or HTTP provider, so there is nothing to report.
    @Test
    fun aTypedResolverOfAnUnrelatedKindIsNotReported() {
        registry.addResolver(KeyStore::class.java, ThrowingKeyStoreResolver())

        assertEquals(emptyList<String>(), warnings(config()))
    }

    @Test
    fun aTypedResolverOfTheFieldsKindIsReported() {
        registry.addResolver(
            CurrentTimeMillisProvider::class.java,
            DefaultKeyResolver(CurrentTimeMillisProvider { 42L }),
        )

        assertEquals(listOf(answered(DefaultKeyResolver::class.java, CLOCK)), warnings(config()))
    }
}
