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

import type { RNHaapiConfiguration } from "./haapi-configuration";
import type { Logger } from "./logging";
import { NO_OP_LOGGER } from "./logging/logger";
import {
    type HaapiManager,
    HaapiManagerImpl,
} from "./haapi-manager";
import {
    type OAuthTokenManager,
    OAuthTokenManagerImpl,
} from "./oauth-token-manager";
import {
    getHaapiNativeModule,
    type IdsvrHaapiReactNativeSdkModule,
} from "./IdsvrHaapiReactNativeSdkModule";
import type { FormActionModel } from "./models/form-action-model";
import type { Link } from "./models/link";
import type { HaapiError } from "./errors";
import { rethrowAsHaapiError } from "./internal/envelope";
import { makeBridgeError } from "./internal/bridge-errors";
import { validateConfiguration } from "./internal/configuration-validation";

/**
 * Token-management-only accessor returned by ``initializeForOAuth``.
 *
 * @remarks
 * Exposes the ``oauthTokenManager`` only. Use this when the host app
 * has a persisted refresh token and wants to refresh access without
 * re-running the HAAPI flow.
 */
export interface OAuthAccessor {
    readonly oauthTokenManager: OAuthTokenManager;

    /**
     * Closes this accessor and releases its native resources.
     *
     * @remarks
     * Other open accessors are unaffected, and this accessor's identity
     * (the iOS ``name`` / Android ``keyStoreAlias`` of its configuration)
     * is free again for ``initializeForHaapi`` / ``initializeForOAuth``.
     * Calling a manager method on a closed accessor throws
     * ``error.code === "HAAPI_ACCESSOR_NOT_INITIALIZED"``.
     */
    close(): void;
}

/**
 * Full HAAPI flow + token-management accessor returned by
 * ``initializeForHaapi``.
 *
 * @remarks
 * Exposes both the ``haapiManager`` (flow operations) and the inherited
 * ``oauthTokenManager`` (token operations).
 */
export interface HaapiAccessor extends OAuthAccessor {
    readonly haapiManager: HaapiManager;
}

/**
 * Builds the synchronous "accessor is closed" error.
 *
 * @internal
 */
function makeAccessorClosedError(): HaapiError {
    return makeBridgeError({
        code: "HAAPI_ACCESSOR_NOT_INITIALIZED",
        message:
            "Accessor is closed. Call initializeForHaapi() or initializeForOAuth() " +
            "to start a new session.",
        recovery: {
            kind: "unrecoverable",
            action: {
                kind: "modifyConfiguration",
                reason: "Call initializeForHaapi() or initializeForOAuth() first.",
            },
        },
    });
}

/**
 * The flow calls of the accessor `accessorId`, in the shape `HaapiManagerImpl`
 * consumes: every call reaches the native module with that id first.
 *
 * @internal
 */
function boundFlowSurface(native: IdsvrHaapiReactNativeSdkModule, accessorId: string) {
    return {
        start: () => native.start(accessorId),
        submitForm: (model: FormActionModel, parameters: Record<string, unknown>) =>
            native.submitForm(accessorId, model, parameters),
        followLink: (link: Link) => native.followLink(accessorId, link),
    };
}

/**
 * The token calls of the accessor `accessorId`, in the shape
 * `OAuthTokenManagerImpl` consumes: every call reaches the native module with
 * that id first.
 *
 * @internal
 */
function boundOAuthSurface(native: IdsvrHaapiReactNativeSdkModule, accessorId: string) {
    return {
        oauthFetchAccessToken: (authorizationCode: string, additionalParameters?: Record<string, string>) =>
            native.oauthFetchAccessToken(accessorId, authorizationCode, additionalParameters),
        oauthRefreshAccessToken: (refreshToken: string, additionalParameters?: Record<string, string>) =>
            native.oauthRefreshAccessToken(accessorId, refreshToken, additionalParameters),
        oauthRevokeAccessToken: (token: string) => native.oauthRevokeAccessToken(accessorId, token),
        oauthRevokeRefreshToken: (token: string) => native.oauthRevokeRefreshToken(accessorId, token),
        oauthCreateDpopProof: (accessToken: string, httpMethod: string, url: string, nonce?: string) =>
            native.oauthCreateDpopProof(accessorId, accessToken, httpMethod, url, nonce),
    };
}

/**
 * Builds an accessor for a full HAAPI authentication flow.
 *
 * @param configuration - The complete HAAPI configuration.
 * @param logger - Optional logger. Omit to disable SDK-side logging
 *   entirely (the SDK substitutes an internal no-op). Pass a
 *   configured ``RNLogger`` (or any custom ``Logger`` implementation)
 *   to receive log events.
 * @throws If an accessor with the same identity — the iOS ``name`` /
 *   Android ``keyStoreAlias`` of the configuration — is already open or
 *   still initializing, whatever its kind:
 *   ``error.code === "HAAPI_ACCESSOR_ALREADY_INITIALIZED"``, before any
 *   native work. Close that accessor first, or give this one its own
 *   identity.
 * @throws If an enumerated configuration field (an algorithm, a ``kind``,
 *   an option) holds a value outside its enum —
 *   ``error.code === "HAAPI_INVALID_CONFIGURATION"`` (category
 *   ``configuration``), before any native work, on both platforms. The
 *   error description names the field and the allowed values.
 *
 * @remarks
 * Accessors with different identities can be open at the same time, each
 * running its own flow and token operations. The identity defaults are the
 * same for every configuration, so an app holding several accessors sets a
 * distinct iOS ``name`` and Android ``keyStoreAlias`` for each.
 *
 * Calls build one accessor at a time: while another ``initializeForHaapi``
 * call is building its accessor, this one waits for that build to end,
 * whether it succeeds or fails, then builds its own.
 * ``initializeForOAuth`` calls don't wait.
 *
 * After ``accessor.close()`` returns, every method on the returned
 * managers throws **synchronously** with
 * ``error.code === "HAAPI_ACCESSOR_NOT_INITIALIZED"``. ``close()``
 * itself is idempotent — calling it more than once is a no-op and the
 * underlying native ``close`` is invoked exactly once.
 */
export async function initializeForHaapi(
    configuration: RNHaapiConfiguration,
    logger: Logger = NO_OP_LOGGER,
): Promise<HaapiAccessor> {
    validateConfiguration(configuration);
    const native = getHaapiNativeModule();
    let accessorId: string;
    try {
        accessorId = await native.initializeForHaapi(configuration);
    } catch (e: unknown) {
        rethrowAsHaapiError(e);
    }

    const haapiImpl = new HaapiManagerImpl(boundFlowSurface(native, accessorId), logger);
    const oauthImpl = new OAuthTokenManagerImpl(boundOAuthSurface(native, accessorId), logger);
    let closed = false;
    const ensureOpen = (): void => {
        if (closed) {
            throw makeAccessorClosedError();
        }
    };

    const haapiManager: HaapiManager = {
        start() {
            ensureOpen();
            return haapiImpl.start();
        },
        submitForm(action, parameters) {
            ensureOpen();
            return haapiImpl.submitForm(action, parameters);
        },
        followLink(link) {
            ensureOpen();
            return haapiImpl.followLink(link);
        },
    };

    const oauthTokenManager: OAuthTokenManager = {
        fetchAccessToken(authorizationCode, additionalParameters) {
            ensureOpen();
            return oauthImpl.fetchAccessToken(authorizationCode, additionalParameters);
        },
        refreshAccessToken(refreshToken, additionalParameters) {
            ensureOpen();
            return oauthImpl.refreshAccessToken(refreshToken, additionalParameters);
        },
        revokeAccessToken(token) {
            ensureOpen();
            return oauthImpl.revokeAccessToken(token);
        },
        revokeRefreshToken(token) {
            ensureOpen();
            return oauthImpl.revokeRefreshToken(token);
        },
        createDpopProof(accessToken, httpMethod, url, nonce) {
            ensureOpen();
            return oauthImpl.createDpopProof(accessToken, httpMethod, url, nonce);
        },
    };

    return {
        haapiManager,
        oauthTokenManager,
        close() {
            if (closed) {
                return;
            }
            closed = true;
            native.close(accessorId);
        },
    } satisfies HaapiAccessor;
}

/**
 * Builds an accessor for OAuth-only operation (no HAAPI flow).
 *
 * @param configuration - The complete HAAPI configuration.
 * @param logger - Optional logger; defaults to no-op (see
 *   ``initializeForHaapi`` for details).
 * @throws If an accessor with the same identity is already open or still
 *   initializing — ``error.code === "HAAPI_ACCESSOR_ALREADY_INITIALIZED"``
 *   (see ``initializeForHaapi``).
 * @throws If an enumerated configuration field holds a value outside its
 *   enum — ``error.code === "HAAPI_INVALID_CONFIGURATION"`` (see
 *   ``initializeForHaapi``).
 *
 * @remarks
 * After ``accessor.close()`` returns, every method on
 * ``oauthTokenManager`` throws synchronously with
 * ``error.code === "HAAPI_ACCESSOR_NOT_INITIALIZED"``. ``close()``
 * itself is idempotent.
 */
export async function initializeForOAuth(
    configuration: RNHaapiConfiguration,
    logger: Logger = NO_OP_LOGGER,
): Promise<OAuthAccessor> {
    validateConfiguration(configuration);
    const native = getHaapiNativeModule();
    let accessorId: string;
    try {
        accessorId = await native.initializeForOAuth(configuration);
    } catch (e: unknown) {
        rethrowAsHaapiError(e);
    }

    const oauthImpl = new OAuthTokenManagerImpl(boundOAuthSurface(native, accessorId), logger);
    let closed = false;
    const ensureOpen = (): void => {
        if (closed) {
            throw makeAccessorClosedError();
        }
    };

    const oauthTokenManager: OAuthTokenManager = {
        fetchAccessToken(authorizationCode, additionalParameters) {
            ensureOpen();
            return oauthImpl.fetchAccessToken(authorizationCode, additionalParameters);
        },
        refreshAccessToken(refreshToken, additionalParameters) {
            ensureOpen();
            return oauthImpl.refreshAccessToken(refreshToken, additionalParameters);
        },
        revokeAccessToken(token) {
            ensureOpen();
            return oauthImpl.revokeAccessToken(token);
        },
        revokeRefreshToken(token) {
            ensureOpen();
            return oauthImpl.revokeRefreshToken(token);
        },
        createDpopProof(accessToken, httpMethod, url, nonce) {
            ensureOpen();
            return oauthImpl.createDpopProof(accessToken, httpMethod, url, nonce);
        },
    };

    return {
        oauthTokenManager,
        close() {
            if (closed) {
                return;
            }
            closed = true;
            native.close(accessorId);
        },
    } satisfies OAuthAccessor;
}
