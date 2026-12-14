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
import se.curity.identityserver.haapi.reactnative.sdk.CurrentTimeMillisProvider
import se.curity.identityserver.haapi.reactnative.sdk.NativeRegistry
import se.curity.identityserver.haapi.reactnative.sdk.RNStorage
import se.curity.identityserver.haapi.reactnative.sdk.ResolverProbe
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.ApplicationContextOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.CurrentTimeMillisProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.HttpUrlConnectionProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNHaapiConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.TokenBindingKind
import se.curity.identityserver.haapi.reactnative.sdk.effectiveTokenBinding

/** An SDK-owned value an initialization uses: the configuration field that selects it, its kind and its key. */
private class UsedValue(
    val field: String,
    val kind: Class<*>,
    val key: String,
)

/**
 * Returns one warning for each app resolver on [registry] that answers — or throws for — an SDK-owned value
 * [config] uses. The SDK uses its own implementation for those values whatever the app resolvers answer; the
 * warnings make the ignored resolvers visible. They name the configuration field, the key and the resolver's
 * type, never a resolved value. Never throws for a configuration it can't read: that value is skipped and the
 * build reports the configuration error.
 */
internal fun ignoredResolverWarnings(
    config: RNHaapiConfigurationRecord,
    registry: NativeRegistry,
): List<String> =
    usedValues(config).flatMap { used ->
        registry.appResolversAnswering(used.kind, used.key).map { probe ->
            when (probe) {
                is ResolverProbe.Answered -> answeredMessage(probe.resolverType, used.key, used.field)
                is ResolverProbe.Threw -> threwMessage(probe.resolverType, probe.failureType, used.key, used.field)
            }
        }
    }

private fun usedValues(config: RNHaapiConfigurationRecord): List<UsedValue> {
    val android = config.androidConfig
    return listOfNotNull(
        UsedValue(
            field = "androidConfig.currentTimeMillisProviderOption",
            kind = CurrentTimeMillisProvider::class.java,
            key = CurrentTimeMillisProviderOption.DEFAULT.value,
        ).takeIf { android.currentTimeMillisProviderOption == CurrentTimeMillisProviderOption.DEFAULT },
        UsedValue(
            field = "androidConfig.httpUrlConnectionProviderOption",
            kind = RNHttpURLConnectionProvider::class.java,
            key = HttpUrlConnectionProviderOption.DEFAULT.value,
        ).takeIf { android.httpUrlConnectionProviderOption == HttpUrlConnectionProviderOption.DEFAULT },
        // The token binding is the one setting whose reading can fail; the build reports that failure.
        runCatching {
            val binding = android.effectiveTokenBinding()
            UsedValue(
                field = "androidConfig.${tokenBindingSetting(android)}.storageOption",
                kind = RNStorage::class.java,
                key = StorageOption.DEFAULT.value,
            ).takeIf { binding?.kind == TokenBindingKind.BOUND && binding.storageOption == StorageOption.DEFAULT }
        }.getOrNull(),
        UsedValue(
            field = "androidConfig.dcrConfiguration.contextOption",
            kind = Context::class.java,
            key = ApplicationContextOption.DEFAULT.value,
        ).takeIf { android.dcrConfiguration?.contextOption == ApplicationContextOption.DEFAULT },
    )
}

/** The token-binding setting [android] carries: the deprecated one when it is set, as it is then the one read. */
@Suppress("DEPRECATION")
private fun tokenBindingSetting(android: AndroidConfigurationRecord) =
    if (android.tokenBoundConfiguration != null) "tokenBoundConfiguration" else "tokenBindingConfiguration"

private fun answeredMessage(
    resolver: String,
    key: String,
    field: String,
) = "NativeRegistry: $resolver answers '$key' for $field, a value the SDK always supplies itself; " +
    "the SDK uses its own. To use your resolver, have it answer 'custom' and select Custom for $field."

private fun threwMessage(
    resolver: String,
    failure: String,
    key: String,
    field: String,
) = "NativeRegistry: $resolver threw $failure when asked for '$key' ($field); " +
    "the SDK uses its own and continues. A resolver should return null for keys it doesn't serve."
