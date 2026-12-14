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

/**
 * Coarse error category used when callers cannot branch on a specific code.
 *
 * @remarks
 * Categories are normalized across iOS/Android. Fallback paths may still vary
 * in precision per platform, but category semantics remain stable.
 */
export type HaapiErrorCategory =
    | 'networking'
    | 'attestation'
    | 'dpop'
    | 'haapi'
    | 'configuration'
    | 'bridge'
    | 'unexpected';

/**
 * Retry timing hint for `recovery.kind === "retryable"`.
 */
export type RetryCondition = 'now' | 'whenAppInForeground';

/**
 * Action payload for `recovery.kind === "unrecoverable"`.
 */
export type UnrecoverableAction =
    | { kind: 'introspectCause' }
    | { kind: 'invalidPlatform' }
    | { kind: 'modifyConfiguration'; reason: string };

/**
 * Recovery recommendation surfaced from native SDK semantics.
 *
 * @remarks
 * `newHaapiFlow` is iOS-specific. Android typically emits retryable or
 * unrecoverable actions.
 */
export type RecoverySuggestion =
    | { kind: 'retryable'; condition: RetryCondition }
    | { kind: 'newHaapiFlow' }
    | { kind: 'unrecoverable'; action: UnrecoverableAction };

/**
 * Server-side OAuth/HAAPI error details surfaced on `HAAPI_SERVER_ERROR`.
 *
 * @remarks
 * `statusCode` is guaranteed on iOS server-error paths and opportunistic on
 * Android depending on source exception shape.
 */
export interface HaapiServerErrorInfo {
    readonly error: string;
    readonly errorDescription: string;
    readonly statusCode?: number;
    readonly errorUri?: string;
}

/**
 * Normalized error shape rethrown to JS callers.
 *
 * @remarks
 * Branch application logic on `code` (or `category` as fallback), not
 * `message` and not `nativeCause`.
 *
 * @example
 * ```ts
 * try {
 *   await accessor.haapiManager.start();
 * } catch (e) {
 *   if (isHaapiError(e) && e.code === HaapiErrorCode.AccessorNotInitialized) {
 *     // initialize first
 *   }
 * }
 * ```
 */
export interface HaapiError extends Error {
    readonly code: string;
    readonly category: HaapiErrorCategory;
    readonly errorDescription?: string;
    readonly failureReason?: string;
    readonly recovery?: RecoverySuggestion;
    readonly serverError?: HaapiServerErrorInfo;
    readonly cause?: string;
    readonly nativeCause?: string;
}

/**
 * Stable error-code constants for all normalized bridge errors.
 *
 * @remarks
 * `DpopNonceRequired` is Android-only and appears when the Android SDK emits
 * nonce retry exceptions.
 *
 * `FlowCacheMiss` fires when the bridge cannot resolve a submitted
 * `FormAction` / `Link` back to a native model. Since HSRN-33 the bridge
 * caches models for the full flow lifetime: problem and continuation
 * (`continueSame` / `polling`) responses no longer evict the prior step's
 * actions/links, and only `start()` or a `followLink` to a *new-step*
 * representation resets the cache. Each accessor caches only its own
 * flow's models. The typical remaining causes for this error are host code
 * reusing a `FormAction` / `Link` reference across `close()` + re-init or
 * after a `followLink` to a new-step representation has reset the cache,
 * and passing one accessor's `FormAction` / `Link` to another open accessor.
 *
 * `StorageUnavailable` means the platform key store is temporarily unavailable
 * (for example, the device is locked). It is retryable: retry when the app is
 * back in the foreground. On Android it can be raised by `initializeForHaapi` /
 * `initializeForOAuth` when stored token-binding values can't be read yet — the
 * values are kept, so a later retry keeps the existing sign-in.
 *
 * `InvalidArgument` means a call's input can't be used. Its description names
 * the parameter and the rule it breaks, never the value. Fix the call;
 * retrying the same input fails again.
 *
 * Six codes report a request or a setup the native SDK refused: nothing was
 * sent, or, for a redirect, nothing was sent to the redirect's target. None of
 * their texts names the refused address.
 *
 * - `ForeignLink` (`haapi`): `followLink` was given a link whose target is
 *   not the configured identity server (`baseUrl`). Open such a link (a
 *   `mailto:` link, a document) with the platform's `Linking` API instead.
 * - `ForeignTarget` (`haapi`): a form submission or an automatic
 *   redirection step targets a scheme and host that are neither the base
 *   URL's nor the authorization endpoint's.
 * - `RedirectRefused` (`networking`): the server answered a request,
 *   token requests included, with an HTTP redirect, which the SDK never
 *   follows; `cause` names the status code. Check the identity server or
 *   reverse-proxy configuration: retrying gives the same result.
 * - `InsecureTransport` (`configuration`): mutual TLS client authentication
 *   is configured and a request URL is not `https`.
 * - `InsecureConfiguration` (`configuration`): initialization refused a
 *   configured address that does not use `https` while
 *   `allowInsecureHttpEndpoints` is off. The recovery is `modifyConfiguration`
 *   and its reason names which address.
 * - `AttestationLimited` (`attestation`, iOS only): the app-wide App Attest
 *   key limit is reached (6 new keys at once, one more each hour), so no new
 *   key was generated. It is retryable when the app is back in the foreground.
 *
 * Every refusal except `AttestationLimited` is unrecoverable for the same
 * request: the fix is in the app's configuration or on the server.
 *
 * @example
 * ```ts
 * if (isHaapiError(err) && err.code === HaapiErrorCode.ServerError) {
 *   // inspect err.serverError
 * }
 *
 * if (isHaapiError(err) && err.code === HaapiErrorCode.Communication) {
 *   // retry path
 * }
 * ```
 */
export const HaapiErrorCode = {
    AccessorAlreadyInitialized: 'HAAPI_ACCESSOR_ALREADY_INITIALIZED',
    AccessorNotInitialized: 'HAAPI_ACCESSOR_NOT_INITIALIZED',
    AccessorWrongKind: 'HAAPI_ACCESSOR_WRONG_KIND',
    FlowCacheMiss: 'HAAPI_FLOW_CACHE_MISS',
    Communication: 'HAAPI_COMMUNICATION',
    ServerError: 'HAAPI_SERVER_ERROR',
    InvalidUrlResponse: 'HAAPI_INVALID_URL_RESPONSE',
    InvalidStatusCode: 'HAAPI_INVALID_STATUS_CODE',
    UnsupportedContentType: 'HAAPI_UNSUPPORTED_CONTENT_TYPE',
    NoResponseData: 'HAAPI_NO_RESPONSE_DATA',
    AttestationNotSupported: 'HAAPI_ATTESTATION_NOT_SUPPORTED',
    AttestationFailure: 'HAAPI_ATTESTATION_FAILURE',
    AttestationKeyGenFailure: 'HAAPI_ATTESTATION_KEY_GEN_FAILURE',
    AttestationRefusedByServer: 'HAAPI_ATTESTATION_REFUSED_BY_SERVER',
    AssertionFailure: 'HAAPI_ASSERTION_FAILURE',
    DpopKeyCreationFailure: 'HAAPI_DPOP_KEY_CREATION_FAILURE',
    DpopProofCreationFailure: 'HAAPI_DPOP_PROOF_CREATION_FAILURE',
    DpopProofFailure: 'HAAPI_DPOP_PROOF_FAILURE',
    DpopNonceRequired: 'HAAPI_DPOP_NONCE_REQUIRED',
    TokenManagerClosed: 'HAAPI_TOKEN_MANAGER_CLOSED',
    TokenManagerExpired: 'HAAPI_TOKEN_MANAGER_EXPIRED',
    TokenManagerAlreadyExists: 'HAAPI_TOKEN_MANAGER_ALREADY_EXISTS',
    IllegalState: 'HAAPI_ILLEGAL_STATE',
    InvalidModel: 'HAAPI_INVALID_MODEL',
    InvalidConfiguration: 'HAAPI_INVALID_CONFIGURATION',
    StorageUnavailable: 'HAAPI_STORAGE_UNAVAILABLE',
    InvalidArgument: 'HAAPI_INVALID_ARGUMENT',
    ForeignLink: 'HAAPI_FOREIGN_LINK',
    ForeignTarget: 'HAAPI_FOREIGN_TARGET',
    RedirectRefused: 'HAAPI_REDIRECT_REFUSED',
    InsecureTransport: 'HAAPI_INSECURE_TRANSPORT',
    InsecureConfiguration: 'HAAPI_INSECURE_CONFIGURATION',
    AttestationLimited: 'HAAPI_ATTESTATION_LIMITED',
    Unexpected: 'HAAPI_UNEXPECTED',
} as const;

/**
 * Runtime union of all stable error-code values.
 */
export type HaapiErrorCode = typeof HaapiErrorCode[keyof typeof HaapiErrorCode];

const HAAPI_ERROR_CATEGORIES: ReadonlyArray<HaapiErrorCategory> = [
    'networking',
    'attestation',
    'dpop',
    'haapi',
    'configuration',
    'bridge',
    'unexpected',
];

function isKnownCategory(value: string): value is HaapiErrorCategory {
    return HAAPI_ERROR_CATEGORIES.indexOf(value as HaapiErrorCategory) >= 0;
}

/**
 * Type guard for normalized `HaapiError` payloads.
 */
export function isHaapiError(value: unknown): value is HaapiError {
    if (typeof value !== 'object' || value == null) {
        return false;
    }
    const candidate = value as Partial<HaapiError>;
    return (
        typeof candidate.code === 'string' &&
        typeof candidate.category === 'string' &&
        isKnownCategory(candidate.category)
    );
}
