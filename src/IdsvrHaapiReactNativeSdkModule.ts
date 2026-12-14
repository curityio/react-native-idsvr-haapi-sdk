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
import { requireNativeModule } from 'expo-modules-core';
import type { RNHaapiConfiguration } from "./haapi-configuration";
import type { HaapiResponse } from "./models/haapi-response";
import type { FormActionModel } from "./models/form-action-model";
import type { Link } from "./models/link";
import type { TokenResponse } from "./models/token-response";
import type { RNLoggerConfiguration } from "./logging/rn-logger-configuration";

// Internal — this interface mirrors the `AsyncFunction` / `Function`
// declarations on the native iOS (Swift) and Android (Kotlin) modules.
// Host apps consume the SDK via the `initializeForHaapi` /
// `initializeForOAuth` factories and the `HaapiAccessor` / `OAuthAccessor`
// they return; this surface is not exported from the package entry.
//
// The native store holds any number of accessors, one per identity (the iOS
// configuration `name`, the Android `keyStoreAlias`). Each init resolves with
// the new accessor's id, and every other call takes that id first, so a call
// only ever reaches the accessor it was made for.
//
// Surface:
//   - `initializeForHaapi` / `initializeForOAuth` — async builders; resolve
//     with the accessor id.
//   - Flow methods (`start`, `submitForm`, `followLink`) — require the id of a
//     HAAPI accessor.
//   - OAuth token methods (`oauthFetchAccessToken` /
//     `oauthRefreshAccessToken` / `oauthRevokeAccessToken` /
//     `oauthRevokeRefreshToken` / `oauthCreateDpopProof`) — require the id of
//     an OAuth or HAAPI accessor.
//   - `close` — closes the accessor with that id.
//
// Errors carry stable `error.code` values:
// `HAAPI_ACCESSOR_ALREADY_INITIALIZED` (an accessor with the same identity is
// open or initializing) / `HAAPI_ACCESSOR_NOT_INITIALIZED` (no open accessor
// has that id) / `HAAPI_ACCESSOR_WRONG_KIND`.
//
// `submitForm` takes the bare `FormActionModel`, not a `FormAction` —
// the named→positional adaptation lives in `HaapiManagerImpl` so this
// surface mirrors what the native bridges actually consume.
export interface IdsvrHaapiReactNativeSdkModule {
    /**
     * Builds a HAAPI accessor (full flow + OAuth), stores it on the native
     * `HaapiAccessorStore` and resolves with its id. Throws with
     * `code === "HAAPI_ACCESSOR_ALREADY_INITIALIZED"` if an accessor with the
     * same identity is open or initializing.
     */
    initializeForHaapi(configuration: RNHaapiConfiguration): Promise<string>;

    /**
     * Builds an OAuth-only accessor (no HAAPI flow), stores it on the native
     * `HaapiAccessorStore` and resolves with its id. Throws with
     * `code === "HAAPI_ACCESSOR_ALREADY_INITIALIZED"` if an accessor with the
     * same identity is open or initializing.
     */
    initializeForOAuth(configuration: RNHaapiConfiguration): Promise<string>;

    /**
     * Starts the HAAPI authentication flow of the accessor `accessorId`.
     *
     * @throws If no HAAPI accessor is open with that id (codes
     *   `HAAPI_ACCESSOR_NOT_INITIALIZED` / `HAAPI_ACCESSOR_WRONG_KIND`).
     */
    start(accessorId: string): Promise<HaapiResponse>;

    /**
     * Submits a form action from the current HAAPI step.
     *
     * @param model - The bare `FormActionModel` (not a wrapping `FormAction`).
     * @param parameters - Key-value map of form field values. Values may be any
     *   JSON-serialisable type (`string`, `number`, `boolean`, `null`, nested
     *   objects, arrays) to match the native iOS / Android signatures. For
     *   `GET` form actions, the native side rejects non-string values.
     */
    submitForm(accessorId: string, model: FormActionModel, parameters: Record<string, unknown>): Promise<HaapiResponse>;

    /**
     * Follows a link from the current HAAPI step.
     */
    followLink(accessorId: string, link: Link): Promise<HaapiResponse>;

    /**
     * Exchanges an authorization code (obtained from a completed HAAPI flow)
     * for an OAuth `TokenResponse`.
     *
     * @remarks
     * DPoP is handled internally by the SDK and is never crossed through
     * the JS bridge. When token binding is configured, the native SDK binds
     * the issued tokens to the key of the completed flow, on both platforms;
     * when it is off, no DPoP proof is sent. No JS-side wiring is needed.
     */
    oauthFetchAccessToken(
        accessorId: string,
        authorizationCode: string,
        additionalParameters?: Record<string, string>,
    ): Promise<TokenResponse>;

    /**
     * Refreshes an access token using a refresh token.
     *
     * @remarks
     * DPoP is handled internally by the SDK and is never crossed through
     * the JS bridge. When token binding is configured, the native SDK signs
     * the refresh with the key its refresh token is bound to, on both
     * platforms and for either accessor kind, so no JS-side wiring is needed.
     */
    oauthRefreshAccessToken(
        accessorId: string,
        refreshToken: string,
        additionalParameters?: Record<string, string>,
    ): Promise<TokenResponse>;

    /**
     * Revokes an access token. Resolves on success; rejects on transport error.
     */
    oauthRevokeAccessToken(accessorId: string, token: string): Promise<void>;

    /**
     * Revokes a refresh token. Resolves on success; rejects on transport error.
     */
    oauthRevokeRefreshToken(accessorId: string, token: string): Promise<void>;

    /**
     * Signs a DPoP proof for a request with the key the access token is bound
     * to; `null` when none is. Inputs arrive validated and normalized by
     * `OAuthTokenManagerImpl`; the bridges re-check only that the URL parses.
     */
    oauthCreateDpopProof(
        accessorId: string,
        accessToken: string,
        httpMethod: string,
        url: string,
        nonce?: string,
    ): Promise<string | null>;

    /**
     * Closes the accessor `accessorId` and releases its native resources; the
     * other open accessors are untouched. Does nothing for an id that is not
     * open.
     *
     * @remarks
     * Synchronous. The accessor's identity is free again afterwards.
     */
    close(accessorId: string): void;

    /**
     * Applies the given configuration to the native HAAPI logger.
     *
     * @remarks
     * Sets the minimum severity level and the sensitive-value masking flag
     * in a single bridge call so the values are applied atomically.
     *
     * @internal Called by {@link RNLogger} at construction time only.
     */
    configureLogger(configuration: RNLoggerConfiguration): Promise<void>;
}

// Internal helper consumed by the `initializeForHaapi` /
// `initializeForOAuth` factories. Typed pass-through to
// `requireNativeModule`.
export function getHaapiNativeModule(): IdsvrHaapiReactNativeSdkModule {
    return requireNativeModule("IdsvrHaapiReactNativeSdk");
}
