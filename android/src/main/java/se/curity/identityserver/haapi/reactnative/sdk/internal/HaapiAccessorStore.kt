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

import se.curity.identityserver.haapi.android.sdk.HaapiAccessor
import se.curity.identityserver.haapi.android.sdk.HaapiManagerAccessor
import java.util.UUID

/**
 * Thread-safe store of the open accessors — any number of them, one per identity — each a
 * [HaapiAccessor] (full HAAPI flow + tokens) or an OAuth-only accessor, with the bridges built from it.
 *
 * The store is the single source of truth for "which accessors are open?". It is written by
 * `initializeForHaapi` / `initializeForOAuth` / `close` on the Expo module, and read by every flow /
 * OAuth bridge method to resolve the accessor its id names. Access is guarded by the store's monitor,
 * mirroring the thread-safety pattern used by [se.curity.identityserver.haapi.reactnative.sdk.NativeRegistry];
 * the monitor is held only around the map, never across a build or a native close.
 *
 * **Identity.** An accessor's identity is the Android `keyStoreAlias` — the key the native SDK allows one
 * open session per. The store refuses a second accessor, of either kind, whose identity is already open
 * or being built.
 *
 * **Ids.** [reserve] issues the accessor's id before anything is built; the id is never reused, so a call
 * carrying a closed accessor's id can never reach a newer accessor opened with the same identity.
 *
 * The [closeHaapi] constructor parameter is an injection point so tests can observe the close behavior
 * without constructing a real native [se.curity.identityserver.haapi.android.sdk.HaapiManager] (whose
 * constructor is internal to the HAAPI SDK). Production code uses the default closure, which delegates
 * to `haapiManager.close()`.
 */
internal class HaapiAccessorStore(
    private val closeHaapi: (HaapiAccessor) -> Unit = { it.haapiManager.close() },
) {
    /**
     * Stable error codes surfaced to JS via `error.code`. These must stay
     * backwards-compatible once shipped.
     */
    companion object {
        const val ERROR_ALREADY_INITIALIZED = "HAAPI_ACCESSOR_ALREADY_INITIALIZED"
        const val ERROR_NOT_INITIALIZED = "HAAPI_ACCESSOR_NOT_INITIALIZED"
        const val ERROR_WRONG_KIND = "HAAPI_ACCESSOR_WRONG_KIND"

        /**
         * Raised by the flow bridge when a `submitForm` / `followLink`
         * record can't be matched to a cached native model — typically
         * because the host kept a `FormAction` / `Link` from another flow:
         * an earlier one, or another accessor's.
         */
        const val ERROR_FLOW_CACHE_MISS = "HAAPI_FLOW_CACHE_MISS"

        /** Process-wide singleton. Tests should construct their own instance. */
        internal val shared = HaapiAccessorStore()
    }

    /**
     * Errors thrown by the store. The stable [code] on each instance is what
     * the Expo module forwards to JS so callers can branch on `error.code`.
     *
     * The optional [cause] preserves any wrapped underlying [Throwable] so
     * stack traces survive the wrap — useful when the bridge layer wraps a
     * downstream failure (e.g. an SDK or runtime exception) in a stable
     * code rather than swallowing it.
     */
    class StoreException(
        val code: String,
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause)

    /** An open accessor: the native accessor and the bridges built from it. */
    class Entry(
        val accessor: HaapiManagerAccessor,
        /** The flow bridge — present only for a [HaapiAccessor]. It owns the accessor's flow cache. */
        val flowBridge: RNHaapiManagerBridge?,
        val oauthBridge: RNOAuthTokenManagerBridge,
    )

    private sealed class Slot(
        val identity: String,
    ) {
        /** Claimed by an initialization still building its accessor. */
        class Reserved(
            identity: String,
        ) : Slot(identity)

        class Open(
            identity: String,
            val entry: Entry,
        ) : Slot(identity)
    }

    private val slots = mutableMapOf<String, Slot>()

    /** Whether no accessor is open or being built. */
    val isEmpty: Boolean
        @Synchronized get() = slots.isEmpty()

    /**
     * Claims [identity] for an initialization about to build, and issues the accessor's id. Callers must
     * follow a success with exactly one of [commit] or [cancelReservation].
     *
     * Claiming before the build is what keeps a refused initialization from doing any native work: the
     * native SDK would otherwise detect the duplicate itself, with its own error, after building.
     *
     * @throws StoreException with code [ERROR_ALREADY_INITIALIZED] if an accessor with [identity] is open
     *   or being built.
     */
    @Synchronized
    fun reserve(identity: String): String {
        if (slots.values.any { it.identity == identity }) {
            throw StoreException(ERROR_ALREADY_INITIALIZED, ALREADY_INITIALIZED_MESSAGE)
        }
        return UUID.randomUUID().toString().also { slots[it] = Slot.Reserved(identity) }
    }

    /**
     * Releases the reservation [id] after a failed build, so one bad configuration cannot block its
     * identity. Does nothing once [id] is open or gone — a late cancel never releases anything else.
     */
    @Synchronized
    fun cancelReservation(id: String) {
        if (slots[id] is Slot.Reserved) slots.remove(id)
    }

    /**
     * Checks that the reservation [id] still stands, so an init that waited to build doesn't build for a
     * JS context that is gone.
     *
     * @throws StoreException with code [ERROR_NOT_INITIALIZED] if the reservation is gone — closed, or
     *   dropped by [clear].
     */
    @Synchronized
    fun requireReserved(id: String) {
        if (slots[id] !is Slot.Reserved) throw notInitialized()
    }

    /**
     * Opens the accessor [id] reserved.
     *
     * @throws StoreException with code [ERROR_NOT_INITIALIZED] if the reservation is gone — closed, or
     *   dropped by [clear] when the JS context went away. The caller then closes what it built: nothing
     *   could ever close it here.
     */
    @Synchronized
    fun commit(
        id: String,
        entry: Entry,
    ) {
        val reserved = slots[id] as? Slot.Reserved ?: throw notInitialized()
        slots[id] = Slot.Open(reserved.identity, entry)
    }

    /**
     * The flow bridge of the HAAPI accessor [id].
     *
     * @throws StoreException with code [ERROR_NOT_INITIALIZED] if no accessor is open with [id].
     * @throws StoreException with code [ERROR_WRONG_KIND] if it is OAuth-only.
     */
    fun requireHaapi(id: String): RNHaapiManagerBridge =
        requireEntry(id).flowBridge
            ?: throw StoreException(ERROR_WRONG_KIND, WRONG_KIND_MESSAGE)

    /**
     * The OAuth bridge of the accessor [id], of either kind.
     *
     * @throws StoreException with code [ERROR_NOT_INITIALIZED] if no accessor is open with [id].
     */
    fun requireOAuth(id: String): RNOAuthTokenManagerBridge = requireEntry(id).oauthBridge

    @Synchronized
    private fun requireEntry(id: String): Entry = (slots[id] as? Slot.Open)?.entry ?: throw notInitialized()

    /**
     * Closes the accessor [id] and frees its identity: removes it, then — outside the monitor — closes its
     * native [se.curity.identityserver.haapi.android.sdk.HaapiManager] (a [HaapiAccessor] only; an
     * OAuth-only accessor holds none). Ends a reservation too, so a build still running for [id] cannot
     * commit. Does nothing for an id that is not there.
     *
     * @return the closed accessor's flow bridge, for the caller to clear its cache.
     */
    fun close(id: String): RNHaapiManagerBridge? {
        val removed = synchronized(this) { slots.remove(id) } as? Slot.Open ?: return null
        return removed.entry.closed()
    }

    /**
     * Closes every accessor and drops every reservation, so a build still running cannot commit — called
     * when the JS context goes away, leaving nothing that could close what it would store.
     *
     * @return the closed accessors' flow bridges, for the caller to clear their caches.
     */
    fun clear(): List<RNHaapiManagerBridge> {
        val removed =
            synchronized(this) {
                slots.values.toList().also { slots.clear() }
            }
        return removed.filterIsInstance<Slot.Open>().mapNotNull { it.entry.closed() }
    }

    /** Closes the entry's native HaapiManager, if it has one, and returns its flow bridge. */
    private fun Entry.closed(): RNHaapiManagerBridge? {
        (accessor as? HaapiAccessor)?.let(closeHaapi)
        return flowBridge
    }

    private fun notInitialized() = StoreException(ERROR_NOT_INITIALIZED, NOT_INITIALIZED_MESSAGE)
}

private const val ALREADY_INITIALIZED_MESSAGE =
    "An accessor with this identity is already open. Close it first, or give the new accessor its own " +
        "identity (iOS name, Android keyStoreAlias)."

private const val NOT_INITIALIZED_MESSAGE =
    "No open accessor for this call. Call initializeForHaapi() or initializeForOAuth()."

private const val WRONG_KIND_MESSAGE =
    "This accessor is OAuth-only. Use an accessor from initializeForHaapi() for flow methods."
