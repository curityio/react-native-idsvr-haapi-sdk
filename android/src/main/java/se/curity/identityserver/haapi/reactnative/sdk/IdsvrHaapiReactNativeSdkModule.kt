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
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import se.curity.identityserver.haapi.android.driver.DpopKeyPolicy
import se.curity.identityserver.haapi.android.driver.DpopTokenBindingConfiguration
import se.curity.identityserver.haapi.android.driver.HaapiLogger
import se.curity.identityserver.haapi.android.driver.IdsvrHaapiException
import se.curity.identityserver.haapi.android.driver.KeyPairAlgorithmConfig
import se.curity.identityserver.haapi.android.driver.internal.HttpClient
import se.curity.identityserver.haapi.android.sdk.DcrConfiguration
import se.curity.identityserver.haapi.android.sdk.HaapiAccessor
import se.curity.identityserver.haapi.android.sdk.HaapiConfiguration
import se.curity.identityserver.haapi.android.sdk.HaapiManager
import se.curity.identityserver.haapi.android.sdk.OAuthAccessor
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidDcrConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBindingConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.AndroidTokenBoundConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.HttpUrlConnectionProviderOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.KeyPairAlgorithmConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNDpopKeyPolicy
import se.curity.identityserver.haapi.reactnative.sdk.configurations.RNHaapiConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.configurations.StorageOption
import se.curity.identityserver.haapi.reactnative.sdk.configurations.TokenBindingKind
import se.curity.identityserver.haapi.reactnative.sdk.internal.ApplicationContextResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.DefaultHaapiAccessorFactoryProvider
import se.curity.identityserver.haapi.reactnative.sdk.internal.DefaultHaapiFlowInvoker
import se.curity.identityserver.haapi.reactnative.sdk.internal.DefaultOAuthTokenInvoker
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiAccessorBridgeException
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiAccessorFactoryProvider
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiAccessorStore
import se.curity.identityserver.haapi.reactnative.sdk.internal.HaapiErrorNormalizer
import se.curity.identityserver.haapi.reactnative.sdk.internal.InvalidConfigurationException
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNHaapiManagerBridge
import se.curity.identityserver.haapi.reactnative.sdk.internal.RNOAuthTokenManagerBridge
import se.curity.identityserver.haapi.reactnative.sdk.internal.StorageResolver
import se.curity.identityserver.haapi.reactnative.sdk.internal.ignoredResolverWarnings
import se.curity.identityserver.haapi.reactnative.sdk.internal.isDpopKeyFailure
import se.curity.identityserver.haapi.reactnative.sdk.internal.migrateLegacyDefaultStorage
import se.curity.identityserver.haapi.reactnative.sdk.logging.RNLogSink
import se.curity.identityserver.haapi.reactnative.sdk.logging.RNLoggerConfigurationRecord
import se.curity.identityserver.haapi.reactnative.sdk.logging.RNModuleLogger
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNFormActionModelRecord
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNHaapiResponseRecord
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNLinkRecord
import se.curity.identityserver.haapi.reactnative.sdk.representations.RNTokenResponseRecord
import java.net.URI
import java.time.Duration
import kotlin.coroutines.CoroutineContext
import se.curity.identityserver.haapi.android.sdk.OAuthAuthorizationParameters as NativeOAuthAuthorizationParameters

/**
 * Expo Module that bridges the Curity HAAPI SDK to React Native on Android.
 *
 * Exposes `initializeForHaapi(config)` and `initializeForOAuth(config)`
 * async functions that build the matching native accessor, store it with its
 * bridges on [HaapiAccessorStore.shared] and resolve with its id. Every other
 * call carries that id, and JS dispatches flow operations through that
 * accessor's [RNHaapiManagerBridge] and OAuth token operations through its
 * [RNOAuthTokenManagerBridge]. Any number of accessors can be open, one per
 * identity (the `keyStoreAlias`); `close(id)` closes one of them.
 */
class IdsvrHaapiReactNativeSdkModule : Module() {
    /** Builder seam — production wires [DefaultHaapiAccessorFactoryProvider]; tests override with a stub. */
    internal var factoryProvider: HaapiAccessorFactoryProvider = DefaultHaapiAccessorFactoryProvider()

    /** Accessor store seam — defaults to the process-wide singleton. Tests override for isolation. */
    internal var accessorStore: HaapiAccessorStore = HaapiAccessorStore.shared

    /**
     * Held while the native SDK builds a HAAPI accessor — see [handleInitializeForHaapi]. Process-wide by
     * default, as the native attestation check it guards is; tests override for isolation.
     */
    internal var haapiBuildLock: Mutex = sharedHaapiBuildLock

    /** The default storage resolver the live accessors share — see [registerDefaultResolvers]. */
    private var sharedStorageResolver: StorageResolver? = null
    private val defaultResolversLock = Any()

    /** Application context source — defaults to `appContext.reactContext.applicationContext`. Tests override. */
    internal var applicationContextProvider: () -> Context = {
        requireNotNull(appContext.reactContext?.applicationContext) {
            "Application context is not available"
        }
    }

    /** Coroutine context source — defaults to `appContext.backgroundCoroutineScope.coroutineContext`. Tests override. */
    internal var coroutineContextProvider: () -> CoroutineContext = {
        appContext.backgroundCoroutineScope.coroutineContext
    }

    /**
     * Structured logger that sends events to JavaScript via `onLog`.
     * Internal `var` so module-level integration tests can substitute a
     * mock — the production logger reaches into `appContext`, which is
     * uninitialized when tests construct the module without a live
     * Expo runtime.
     */
    internal var log: RNModuleLogger = RNModuleLogger(this)

    override fun definition() =
        ModuleDefinition {
            Name("IdsvrHaapiReactNativeSdk")

            Events("onLog")

            OnCreate {
                installNativeLogBridge()
                log.info("The JS context is created/reloaded.")
            }

            OnDestroy {
                log.info("The JS context is torn down.")
                // Unbind the active module from the shared sink before tearing
                // down, so a stray native log emitted between OnDestroy and the
                // next OnCreate isn't routed at a dead module. The sink itself
                // stays installed on the process-wide HaapiLogger.
                RNLogSink.shared.detach()
                handleCloseAll()
            }

            AsyncFunction("initializeForHaapi") Coroutine { config: RNHaapiConfigurationRecord ->
                handleInitializeForHaapi(config)
            }

            AsyncFunction("initializeForOAuth") Coroutine { config: RNHaapiConfigurationRecord ->
                handleInitializeForOAuth(config)
            }

            AsyncFunction("start") Coroutine { accessorId: String ->
                handleStart(accessorId)
            }

            AsyncFunction("submitForm") Coroutine
                { accessorId: String, formModel: RNFormActionModelRecord, parameters: Map<String, Any> ->
                    handleSubmitForm(accessorId, formModel, parameters)
                }

            AsyncFunction("followLink") Coroutine { accessorId: String, linkRecord: RNLinkRecord ->
                handleFollowLink(accessorId, linkRecord)
            }

            AsyncFunction("oauthFetchAccessToken") Coroutine
                { accessorId: String, authorizationCode: String, additionalParameters: Map<String, String>? ->
                    handleOAuthFetchAccessToken(accessorId, authorizationCode, additionalParameters)
                }

            AsyncFunction("oauthRefreshAccessToken") Coroutine
                { accessorId: String, refreshToken: String, additionalParameters: Map<String, String>? ->
                    handleOAuthRefreshAccessToken(accessorId, refreshToken, additionalParameters)
                }

            AsyncFunction("oauthRevokeAccessToken") Coroutine { accessorId: String, token: String ->
                handleOAuthRevokeAccessToken(accessorId, token)
            }

            AsyncFunction("oauthRevokeRefreshToken") Coroutine { accessorId: String, token: String ->
                handleOAuthRevokeRefreshToken(accessorId, token)
            }

            AsyncFunction("oauthCreateDpopProof") Coroutine
                { accessorId: String, accessToken: String, httpMethod: String, url: String, nonce: String? ->
                    handleOAuthCreateDpopProof(accessorId, accessToken, httpMethod, url, nonce)
                }

            Function("close") { accessorId: String ->
                log.info("close")
                handleClose(accessorId)
            }

            AsyncFunction("configureLogger") { configuration: RNLoggerConfigurationRecord ->
                handleConfigureLogger(configuration)
            }
        }

    // region Handlers (internal for testing)

    /**
     * Builds a [HaapiAccessor], stores it with both its bridges and returns its id. Throws
     * [HaapiAccessorBridgeException] with code `HAAPI_ACCESSOR_ALREADY_INITIALIZED` if an accessor with
     * the same `keyStoreAlias` is open or being built.
     *
     * Each init provides the SDK's own context and storage resolvers to [NativeRegistry.shared], replacing
     * the previous ones, so repeated inits never accumulate them; the live accessors share one default
     * storage ([registerDefaultResolvers]).
     *
     * Reserve before building (HSRN-42): the reverse order let the native SDK's
     * duplicate detection answer first whenever the init reused the key store
     * alias, making the documented code unreachable and performing a full accessor
     * build (DCR registration, attestation) only to tear it down.
     *
     * The native build runs under [haapiBuildLock]: the native SDK's attestation check runs one at a time in
     * the process and fails a second one that starts meanwhile, so an init for another identity waits here
     * until the build in progress has ended. The lock is taken after the reservation, so a same-identity
     * init is still refused at once. An init whose reservation a teardown dropped while it waited fails
     * without building, so a reloaded context's first init doesn't wait behind a build nobody can use.
     *
     * An init that does not commit, whatever stops it and wherever, is undone by
     * [abandonInitialization].
     */
    internal suspend fun handleInitializeForHaapi(config: RNHaapiConfigurationRecord): String =
        HaapiErrorNormalizer.normalizeThrown {
            log.debug("initializeForHaapi called with config: $config")
            val applicationContext = applicationContextProvider()
            val coroutineCtx = coroutineContextProvider()
            val id =
                try {
                    accessorStore.reserve(config.androidConfig.keyStoreAlias)
                } catch (e: Exception) {
                    logInitializeForHaapiFailure(e)
                    throw e
                }
            warnAboutIgnoredResolvers(config)
            var built: HaapiAccessor? = null
            var committed = false
            try {
                val storageResolver = registerDefaultResolvers(applicationContext)
                val accessor =
                    haapiBuildLock.withLock {
                        storeRequireReserved(id)
                        factoryProvider
                            .createForHaapi(config, applicationContext, coroutineCtx)
                            .also { built = it }
                    }
                migrateLegacyStorageWhenUnbound(config, applicationContext, storageResolver)
                // The manager's effective configuration, not the one passed in: the native SDK drops
                // attestation when it falls back to dynamic client registration.
                val effective = accessor.haapiManager.haapiConfiguration
                storeCommit(
                    id,
                    HaapiAccessorStore.Entry(
                        accessor = accessor,
                        flowBridge =
                            RNHaapiManagerBridge(
                                invoker = DefaultHaapiFlowInvoker(accessor.haapiManager, coroutineCtx),
                                keyStoreFailureIsDpopKey =
                                    isDpopKeyFailure(effective.useAttestation, effective.dpopTokenBinding?.keyType),
                            ),
                        oauthBridge =
                            RNOAuthTokenManagerBridge(
                                invoker = DefaultOAuthTokenInvoker(accessor.oAuthTokenManager, coroutineCtx),
                            ),
                    ),
                )
                committed = true
            } catch (e: Exception) {
                logInitializeForHaapiFailure(e)
                throw e
            } finally {
                if (!committed) abandonInitialization(id, built?.haapiManager)
            }
            log.info("HaapiAccessor created (HAAPI mode)")
            id
        }

    /**
     * Builds an [OAuthAccessor], stores it with its OAuth bridge and returns its id. Throws
     * [HaapiAccessorBridgeException] with code `HAAPI_ACCESSOR_ALREADY_INITIALIZED` if an accessor with
     * the same `keyStoreAlias` is open or being built.
     *
     * Reserve before building — see [handleInitializeForHaapi] (HSRN-42).
     *
     * An init that does not commit is undone by [abandonInitialization], with no native
     * [HaapiManager] to close (the OAuth-only path doesn't construct one) — the just-built
     * [OAuthAccessor] is simply dropped so it can be collected.
     */
    internal suspend fun handleInitializeForOAuth(config: RNHaapiConfigurationRecord): String =
        HaapiErrorNormalizer.normalizeThrown {
            log.debug("initializeForOAuth called with config: $config")
            val applicationContext = applicationContextProvider()
            val coroutineCtx = coroutineContextProvider()
            val id =
                try {
                    accessorStore.reserve(config.androidConfig.keyStoreAlias)
                } catch (e: Exception) {
                    log.error("Failed to initializeForOAuth: $e")
                    throw e
                }
            warnAboutIgnoredResolvers(config)
            var committed = false
            try {
                val storageResolver = registerDefaultResolvers(applicationContext)
                val accessor = factoryProvider.createForOAuth(config, applicationContext)
                migrateLegacyStorageWhenUnbound(config, applicationContext, storageResolver)
                storeCommit(
                    id,
                    HaapiAccessorStore.Entry(
                        accessor = accessor,
                        flowBridge = null,
                        oauthBridge =
                            RNOAuthTokenManagerBridge(
                                invoker = DefaultOAuthTokenInvoker(accessor.oAuthTokenManager, coroutineCtx),
                            ),
                    ),
                )
                committed = true
            } catch (e: Exception) {
                log.error("Failed to initializeForOAuth: $e")
                throw e
            } finally {
                if (!committed) abandonInitialization(id, built = null)
            }
            log.info("OAuthAccessor created (OAuth-only mode)")
            id
        }

    /**
     * Formats and logs an `initializeForHaapi` failure, surfacing the
     * structured fields of an [IdsvrHaapiException] when present.
     * Used by both the build-side and the store-side catch paths so the
     * log line shape stays consistent regardless of where the error came
     * from.
     */
    private fun logInitializeForHaapiFailure(e: Exception) {
        val maybeIdsvr = e as? IdsvrHaapiException
        if (maybeIdsvr != null) {
            log.error(
                "Failed to initializeForHaapi: {message: ${maybeIdsvr.message}, " +
                    "error: ${maybeIdsvr.error}, errorDescription: ${maybeIdsvr.errorDescription}}",
            )
        } else {
            log.error("Failed to initializeForHaapi: $e")
        }
    }

    internal suspend fun handleStart(accessorId: String): RNHaapiResponseRecord =
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireHaapiManagerBridge(accessorId)
            log.info("start")
            bridge.start()
        }

    internal suspend fun handleSubmitForm(
        accessorId: String,
        formModel: RNFormActionModelRecord,
        parameters: Map<String, Any>,
    ): RNHaapiResponseRecord =
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireHaapiManagerBridge(accessorId)
            log.info("submitForm")
            bridge.submitForm(formModel, parameters)
        }

    internal suspend fun handleFollowLink(
        accessorId: String,
        linkRecord: RNLinkRecord,
    ): RNHaapiResponseRecord =
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireHaapiManagerBridge(accessorId)
            log.info("followLink")
            bridge.followLink(linkRecord)
        }

    internal suspend fun handleOAuthFetchAccessToken(
        accessorId: String,
        authorizationCode: String,
        additionalParameters: Map<String, String>?,
    ): RNTokenResponseRecord =
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireOAuthBridge(accessorId)
            log.info("oauthFetchAccessToken")
            bridge.fetchAccessToken(authorizationCode, additionalParameters)
        }

    internal suspend fun handleOAuthRefreshAccessToken(
        accessorId: String,
        refreshToken: String,
        additionalParameters: Map<String, String>?,
    ): RNTokenResponseRecord =
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireOAuthBridge(accessorId)
            log.info("oauthRefreshAccessToken")
            bridge.refreshAccessToken(refreshToken, additionalParameters)
        }

    internal suspend fun handleOAuthRevokeAccessToken(
        accessorId: String,
        token: String,
    ) {
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireOAuthBridge(accessorId)
            log.info("oauthRevokeAccessToken")
            bridge.revokeAccessToken(token)
        }
    }

    internal suspend fun handleOAuthRevokeRefreshToken(
        accessorId: String,
        token: String,
    ) {
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireOAuthBridge(accessorId)
            log.info("oauthRevokeRefreshToken")
            bridge.revokeRefreshToken(token)
        }
    }

    // Logs the operation name only: the token, URL and nonce never reach a log line.
    internal suspend fun handleOAuthCreateDpopProof(
        accessorId: String,
        accessToken: String,
        httpMethod: String,
        url: String,
        nonce: String?,
    ): String? =
        HaapiErrorNormalizer.normalizeThrown {
            val bridge = requireOAuthBridge(accessorId)
            log.info("oauthCreateDpopProof")
            bridge.createDpopProof(accessToken, httpMethod, url, nonce)
        }

    /**
     * Applies the host's logger configuration to the native [HaapiLogger].
     *
     * Re-asserts [HaapiLogger.enabled] for the same reason
     * [installNativeLogBridge] sets it: the flag is a process-wide global
     * shared with everything using the HAAPI driver, and `RNLogLevel` has no
     * "off" value — so whenever the host (re)configures logging the intended
     * state is "logs flow at the chosen level". Opening the valve here keeps
     * `configureLogger` self-sufficient: if anything else in the process had
     * flipped `enabled` off, the host's only logging-control entry point still
     * restores native log delivery instead of silently doing nothing. (HSRN-34)
     */
    internal fun handleConfigureLogger(configuration: RNLoggerConfigurationRecord) {
        HaapiLogger.enabled = true
        HaapiLogger.setLevel(configuration.logLevel.toHaapiLogLevel())
        HaapiLogger.isSensitiveValueMasked = configuration.isSensitiveValueMasked
    }

    /**
     * Closes the accessor [accessorId]; the others stay open. Drops its flow-lifetime cache (form-action
     * models + links) too: the bridge is unreachable afterwards, so the cache would be GC'd anyway — but
     * the explicit teardown keeps memory pressure off the next flow init.
     */
    internal fun handleClose(accessorId: String) {
        accessorStore.close(accessorId)?.clearCaches()
        releaseDefaultResolversWhenIdle()
    }

    /** Closes every accessor and drops every reservation — the JS context is going away. */
    internal fun handleCloseAll() {
        accessorStore.clear().forEach { it.clearCaches() }
        releaseDefaultResolversWhenIdle()
    }

    // endregion

    // region Private helpers

    /**
     * Wires the native [HaapiLogger] into the JS log bridge so native SDK
     * log statements reach the `onLog` event.
     *
     * The valve must be opened explicitly: the HAAPI driver ships as a
     * release AAR, so [HaapiLogger.enabled] defaults to `false` (it tracks
     * `BuildConfig.DEBUG`). While it stays closed, `HaapiLogger.shouldLog(...)`
     * returns `false` for every level and the [RNLogSink] appended here
     * never receives an event — the bridge would wire up the whole JS log
     * path and then silently drop every native SDK log. Setting
     * [HaapiLogger.enabled] makes the configured level (default
     * [HaapiLogger.LogLevel.ERROR], adjustable via `configureLogger`) the
     * single gate on what flows to JS. (HSRN-34)
     *
     * The module's own [log] messages bypass [HaapiLogger] entirely (they
     * call `sendEvent` directly), so they are unaffected by this flag.
     *
     * `OnCreate` runs on every JS-context reload, so this binds the current
     * module to the process-wide [RNLogSink.shared] via [RNLogSink.attach]
     * and installs that single sink on [HaapiLogger] exactly once (see
     * [installSharedLogSinkIfNeeded]). Appending a fresh sink per reload would
     * grow the global logger's sink list unbounded — [HaapiLogger] exposes no
     * public `removeLogSink` — and pin every dead module instance.
     */
    internal fun installNativeLogBridge() {
        HaapiLogger.enabled = true
        HaapiLogger.setLevel(HaapiLogger.LogLevel.ERROR)
        HaapiLogger.isSensitiveValueMasked = true
        RNLogSink.shared.attach(this@IdsvrHaapiReactNativeSdkModule)
        installSharedLogSinkIfNeeded()
    }

    /**
     * Appends [RNLogSink.shared] to the process-wide [HaapiLogger] exactly
     * once. Guarded because `OnCreate` fires on every JS-context reload but
     * the sink must be installed a single time; later reloads only rebind the
     * active module through [RNLogSink.attach]. (HSRN-34)
     */
    private fun installSharedLogSinkIfNeeded() {
        synchronized(sharedLogSinkLock) {
            if (!sharedLogSinkInstalled) {
                HaapiLogger.appendLogSink(RNLogSink.shared)
                sharedLogSinkInstalled = true
            }
        }
    }

    /**
     * Provides the SDK's own `ApplicationContextResolver` and `StorageResolver` to the process-wide
     * [NativeRegistry], replacing the ones a previous initialization provided. They serve the `Default`
     * application context and storage, which the SDK always supplies itself; resolvers the app registers
     * serve only the `Custom` values.
     *
     * Every live accessor shares one: while any accessor is open or being built, a further init reuses the
     * provided `StorageResolver` rather than opening the default storage a second time — a second open
     * would keep its own fallback state and could disagree with the first about which store is in charge,
     * and while the device is locked it would fail the second init while the first works. Instead, a
     * joining init retries that storage in place, so its plaintext fallback ends for every accessor once
     * the encrypted store opens ([StorageResolver.retryEncryptedStorage]). The retry runs outside
     * [defaultResolversLock], which the synchronous `close` takes on the JS thread, so a slow Keystore
     * never holds it up; the init has reserved, so the resolver stays provided meanwhile. With no
     * accessor left ([releaseDefaultResolversWhenIdle]) the next init provides a fresh pair, so a single
     * accessor's app opens the default storage afresh on every init, as before.
     */
    private fun registerDefaultResolvers(context: Context): StorageResolver {
        val (resolver, joining) =
            synchronized(defaultResolversLock) {
                sharedStorageResolver?.let { it to true } ?: run {
                    NativeRegistry.shared.provideSdkResolver(Context::class.java, ApplicationContextResolver(context))
                    newDefaultStorageResolver(context).also {
                        NativeRegistry.shared.provideSdkResolver(RNStorage::class.java, it)
                        sharedStorageResolver = it
                    } to false
                }
            }
        // Outside the lock: the retry may open the Keystore, and close() takes this lock on the JS thread.
        if (joining) resolver.retryEncryptedStorage()
        return resolver
    }

    /**
     * Lets the next init register fresh default resolvers once no accessor is open or being built. Checked
     * under the same lock an init takes after reserving, so an init that has reserved always sees the store
     * non-empty here and keeps the shared resolver.
     */
    private fun releaseDefaultResolversWhenIdle() {
        synchronized(defaultResolversLock) {
            if (accessorStore.isEmpty) sharedStorageResolver = null
        }
    }

    /**
     * Undoes an initialization that did not commit: gives its identity back, then lets the default
     * resolvers go if nothing else is open or being built, then closes the [HaapiManager] it built, if
     * any. A commit refused because a teardown dropped the reservation lands here too; nothing else could
     * ever close what that build made. Cancelling a reservation that is already gone does nothing, and
     * runCatching keeps the error that stopped the init the one reported.
     */
    private fun abandonInitialization(
        id: String,
        built: HaapiManager?,
    ) {
        accessorStore.cancelReservation(id)
        releaseDefaultResolversWhenIdle()
        built?.let { runCatching { it.close() } }
    }

    /** Builds the SDK's default storage resolver for [registerDefaultResolvers]. Replaceable for tests. */
    internal var newDefaultStorageResolver: (Context) -> StorageResolver = { context ->
        StorageResolver(context, warn = { log.warning(it) }, info = { log.info(it) })
    }

    /**
     * Logs a warning for each app resolver on [NativeRegistry.shared] that answers a value the SDK owns and
     * [config] uses: the SDK uses its own, and the warning says how to supply the app's. Never fails
     * initialization.
     */
    private fun warnAboutIgnoredResolvers(config: RNHaapiConfigurationRecord) {
        runCatching { ignoredResolverWarnings(config, NativeRegistry.shared) }
            .onSuccess { warnings -> warnings.forEach { log.warning(it) } }
            .onFailure {
                log.warning("NativeRegistry: the check for ignored resolvers was skipped (${it.javaClass.simpleName}).")
            }
    }

    /**
     * Moves legacy plaintext key material into encrypted storage for a configuration without token
     * binding, through the default [StorageResolver] this initialization provided. Replaceable for tests.
     */
    internal var migrateLegacyStorage: (Context, StorageResolver) -> Unit = { context, resolver ->
        migrateLegacyDefaultStorage(
            plaintext = context.getSharedPreferences(StorageResolver.PLAINTEXT_STORE_NAME, Context.MODE_PRIVATE),
            open = { resolver.resolve(StorageOption.DEFAULT.value) },
            warn = { log.warning(it) },
        )
    }

    /** Runs [migrateLegacyStorage] when the configuration has no token binding; never fails initialization. */
    private fun migrateLegacyStorageWhenUnbound(
        config: RNHaapiConfigurationRecord,
        context: Context,
        storageResolver: StorageResolver,
    ) {
        runCatching {
            val binding = config.androidConfig.effectiveTokenBinding()
            if (binding == null || binding.kind == TokenBindingKind.UNBOUND) {
                migrateLegacyStorage(context, storageResolver)
            }
        }.onFailure { log.warning("Legacy storage migration skipped (${it.javaClass.simpleName}).") }
    }

    private fun storeRequireReserved(id: String) {
        try {
            accessorStore.requireReserved(id)
        } catch (e: HaapiAccessorStore.StoreException) {
            throw HaapiAccessorBridgeException(e)
        }
    }

    private fun storeCommit(
        id: String,
        entry: HaapiAccessorStore.Entry,
    ) {
        try {
            accessorStore.commit(id, entry)
        } catch (e: HaapiAccessorStore.StoreException) {
            throw HaapiAccessorBridgeException(e)
        }
    }

    private fun requireHaapiManagerBridge(accessorId: String): RNHaapiManagerBridge =
        try {
            accessorStore.requireHaapi(accessorId)
        } catch (e: HaapiAccessorStore.StoreException) {
            throw HaapiAccessorBridgeException(e)
        }

    private fun requireOAuthBridge(accessorId: String): RNOAuthTokenManagerBridge =
        try {
            accessorStore.requireOAuth(accessorId)
        } catch (e: HaapiAccessorStore.StoreException) {
            throw HaapiAccessorBridgeException(e)
        }

    // endregion

    private companion object {
        /**
         * Process-wide guard ensuring [RNLogSink.shared] is appended to
         * [HaapiLogger] only once across JS-context reloads. A `companion`
         * (not an instance field) because each reload constructs a fresh
         * module instance but the global logger persists for the process.
         */
        private var sharedLogSinkInstalled = false
        private val sharedLogSinkLock = Any()

        /** The default [haapiBuildLock]: one for the process, so a reloaded JS context shares it. */
        private val sharedHaapiBuildLock = Mutex()
    }
}

/**
 * Creates a native [HaapiConfiguration] from the JavaScript configuration record.
 *
 * This mirrors the iOS `HaapiConfiguration(record:)` convenience init.
 * Called from [DefaultHaapiAccessorFactoryProvider.makeFactory] when the
 * production builder builds the accessor.
 */
internal fun RNHaapiConfigurationRecord.toHaapiConfiguration(context: Context): HaapiConfiguration {
    val androidConfig = this.androidConfig
    val httpHeaders = this.httpHeaders ?: emptyMap()
    val authParams = this.authorizationParameters
    val oauthParams =
        NativeOAuthAuthorizationParameters(
            scope = authParams?.scope ?: emptyList(),
            nonce = authParams?.nonce,
            acrValues = authParams?.acrValues ?: emptyList(),
            extraRequestParameters = authParams?.extraRequestParameters ?: emptyMap(),
        )
    val baseUri = URI(this.baseUrl)
    val tokenEndpointUri = URI(this.tokenEndpointUrl)
    val authorizationEndpointUri = URI(this.authorizationEndpointUrl)
    val revocationEndpointUri = this.revocationEndpointUrl?.let { URI(it) }
    val minTokenTtl = Duration.ofSeconds(this.minTokenTtl.toLong())
    val currentTimeMillisProvider =
        requireNotNull(
            NativeRegistry.shared.currentTimeMillisProvider(androidConfig.currentTimeMillisProviderOption.value),
        ) {
            "No CurrentTimeMillisProvider resolver registered for " +
                "'${androidConfig.currentTimeMillisProviderOption.value}'"
        }.provider
    val tokenBinding =
        androidConfig
            .effectiveTokenBinding()
            .toNativeTokenBinding(context, currentTimeMillisProvider)
    val riskAssessmentContext = context.takeIf { androidConfig.useRiskAssessmentConfiguration }

    if (androidConfig.httpUrlConnectionProviderOption == HttpUrlConnectionProviderOption.DEFAULT) {
        return HaapiConfiguration(
            keyStoreAlias = androidConfig.keyStoreAlias,
            clientId = androidConfig.clientId,
            baseUri = baseUri,
            tokenEndpointUri = tokenEndpointUri,
            authorizationEndpointUri = authorizationEndpointUri,
            authorizationParametersProvider = { oauthParams },
            httpHeadersProvider = { httpHeaders },
            appRedirect = androidConfig.appRedirect,
            isAutoRedirect = this.isAutoRedirect,
            minTokenTtl = minTokenTtl,
            currentTimeMillisProvider = currentTimeMillisProvider,
            revocationEndpointUri = revocationEndpointUri,
            useAttestation = androidConfig.attestationConfiguration.useAttestation,
            dpopTokenBinding = tokenBinding,
            dPoPNonceStack = HttpClient.DPoPNonceStack(),
            tokenEndpointResponseListener = null,
            applicationContext = riskAssessmentContext,
            allowInsecureHttpEndpoints = this.allowInsecureHttpEndpoints,
        )
    } else {
        val httpURLConnectionProvider =
            requireNotNull(
                NativeRegistry.shared.httpURLConnectionProvider(androidConfig.httpUrlConnectionProviderOption.value),
            ) { "No httpUrlConnectionProvider registered for '${androidConfig.httpUrlConnectionProviderOption.value}'" }
        return HaapiConfiguration(
            keyStoreAlias = androidConfig.keyStoreAlias,
            clientId = androidConfig.clientId,
            baseUri = baseUri,
            tokenEndpointUri = tokenEndpointUri,
            authorizationEndpointUri = authorizationEndpointUri,
            authorizationParametersProvider = { oauthParams },
            httpHeadersProvider = { httpHeaders },
            appRedirect = androidConfig.appRedirect,
            isAutoRedirect = this.isAutoRedirect,
            httpUrlConnectionProvider = httpURLConnectionProvider.provider,
            minTokenTtl = minTokenTtl,
            currentTimeMillisProvider = currentTimeMillisProvider,
            revocationEndpointUri = revocationEndpointUri,
            useAttestation = androidConfig.attestationConfiguration.useAttestation,
            dpopTokenBinding = tokenBinding,
            dPoPNonceStack = HttpClient.DPoPNonceStack(),
            tokenEndpointResponseListener = null,
            applicationContext = riskAssessmentContext,
            allowInsecureHttpEndpoints = this.allowInsecureHttpEndpoints,
        )
    }
}

/**
 * The token-binding record this configuration asks for, from the current setting and the deprecated one.
 *
 * The factories map the deprecated `tokenBoundConfiguration` onto `tokenBindingConfiguration`, so it
 * only reaches the bridge in a configuration built without them. It is then read as **bound**, adopting
 * the key at its `keyAlias` with the defaults it always had for missing fields: reading binding the
 * developer asked for as "no binding" would silently drop it.
 *
 * Reading the deprecated setting is this function's job, hence the suppression.
 *
 * @throws InvalidConfigurationException when both are set.
 */
@Suppress("DEPRECATION")
internal fun AndroidConfigurationRecord.effectiveTokenBinding(): AndroidTokenBindingConfigurationRecord? {
    val deprecated = tokenBoundConfiguration ?: return tokenBindingConfiguration
    if (tokenBindingConfiguration != null) {
        throw InvalidConfigurationException(
            "both tokenBindingConfiguration and the deprecated tokenBoundConfiguration are set; " +
                "pass only tokenBindingConfiguration.",
        )
    }
    return deprecated.toTokenBindingRecord()
}

/** The binding the deprecated setting stands for: bound, adopting the key at its alias, legacy key policy. */
private fun AndroidTokenBoundConfigurationRecord.toTokenBindingRecord(): AndroidTokenBindingConfigurationRecord {
    val deprecated = this
    return AndroidTokenBindingConfigurationRecord().apply {
        kind = TokenBindingKind.BOUND
        // The released binding always tried a hardware key first and fell back to software: Auto.
        keyType = RNDpopKeyPolicy.AUTO
        keyPairAlgorithmConfiguration =
            deprecated.keyPairAlgorithmConfiguration ?: KeyPairAlgorithmConfigurationRecord()
        migrateFromLegacyAlias = deprecated.keyAlias ?: "haapi_token_bound_key"
        storageOption = deprecated.storageOption ?: StorageOption.DEFAULT
    }
}

/**
 * Converts an [AndroidTokenBindingConfigurationRecord] to the native [DpopTokenBindingConfiguration], or
 * `null` — no token binding — when the record is absent or [TokenBindingKind.UNBOUND]. No storage is
 * resolved for "no binding".
 *
 * The binding always gets the storage registered for its option, never the native builder's own default:
 * the SDK's default storage opens the same encrypted store but also moves values earlier versions stored
 * unencrypted and reports an unavailable store. No prefix is set, so the binding stays in that store.
 *
 * @throws InvalidConfigurationException when the record states no mode, or is bound without a key type,
 *   algorithm or storage option, or its storage option has no registered resolver.
 *
 * @param context Required by the native builder; storage is always supplied, so it opens nothing.
 * @param currentTimeMillisProvider The time provider resolved from
 *   [AndroidConfigurationRecord.currentTimeMillisProviderOption].
 */
internal fun AndroidTokenBindingConfigurationRecord?.toNativeTokenBinding(
    context: Context,
    currentTimeMillisProvider: () -> Long,
): DpopTokenBindingConfiguration? {
    if (this == null) return null
    when (kind) {
        TokenBindingKind.UNBOUND -> return null

        TokenBindingKind.BOUND -> Unit

        // A value the bridge can't read as a mode is never taken as "no binding".
        null -> throw InvalidConfigurationException("tokenBindingConfiguration: kind is required.")
    }
    val policy =
        this.keyType?.toNativePolicy()
            ?: throw InvalidConfigurationException("tokenBindingConfiguration: keyType is required.")
    val algorithm =
        keyPairAlgorithmConfiguration
            ?: throw InvalidConfigurationException(
                "tokenBindingConfiguration: keyPairAlgorithmConfiguration is required.",
            )
    val storageOption =
        this.storageOption
            ?: throw InvalidConfigurationException("tokenBindingConfiguration: storageOption is required.")
    val algorithmConfig = KeyPairAlgorithmConfig.valueOf(algorithm.jwtAlgorithm)
    val rnStorage =
        NativeRegistry.shared.storage(storageOption.value)
            ?: throw InvalidConfigurationException(
                "tokenBindingConfiguration: no Storage resolver registered for '${storageOption.value}'.",
            )
    // As in the native SDK, a blank alias names no key.
    val aliasToAdopt = migrateFromLegacyAlias?.takeIf { it.isNotBlank() }

    return DpopTokenBindingConfiguration
        .Builder(context) {
            keyType = policy
            keyPairAlgorithmConfig = algorithmConfig
            storage = rnStorage.toStorage()
            this.currentTimeMillisProvider = currentTimeMillisProvider
            migrateFromLegacyAlias = aliasToAdopt
        }.build()
}

private fun RNDpopKeyPolicy.toNativePolicy(): DpopKeyPolicy =
    when (this) {
        RNDpopKeyPolicy.AUTO -> DpopKeyPolicy.Auto
        RNDpopKeyPolicy.HARDWARE -> DpopKeyPolicy.Hardware
        RNDpopKeyPolicy.SOFTWARE -> DpopKeyPolicy.Software
    }

/**
 * Converts this bridge record to a native [DcrConfiguration].
 *
 * Resolves the Android application context via [NativeRegistry] using the [contextOption] key.
 *
 * @throws IllegalArgumentException if no context resolver is registered for the key.
 */
internal fun AndroidDcrConfigurationRecord.toDcrConfiguration(nativeRegistry: NativeRegistry): DcrConfiguration {
    val context = nativeRegistry.applicationContext(this.contextOption.value)
    return context?.let {
        DcrConfiguration(
            templateClientId = this.templateClientId,
            clientRegistrationEndpointUri = URI(clientRegistrationEndpointUrl),
            context = context,
        )
    } ?: throw IllegalArgumentException(
        "Cannot resolve ${contextOption.value}, the context has to be registered for this key.",
    )
}
