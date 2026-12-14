/*
 * Copyright (C) 2026 Curity AB. All rights reserved.
 *
 * The contents of this file are the property of Curity AB.
 * You may not copy or use this file, in either source code
 * or executable form, except in compliance with terms
 * set by Curity AB.
 *
 * For further information, please contact Curity AB.
 */

// Guards the wording of the warning both native modules log when an app resolver answers a value the SDK
// always supplies itself. Developers search their logs for it and the docs quote it, so iOS and Android must
// say the same thing. The messages are read from the native sources, so the check runs without a native build.
//
// Fix on failure: change the message on both platforms (and the docs that quote it) together.

import * as fs from "fs";
import * as path from "path";

const ROOT = path.resolve(__dirname, "..", "..");
const KOTLIN_AUDIT = path.join(
    ROOT,
    "android/src/main/java/se/curity/identityserver/haapi/reactnative/sdk/internal/IgnoredResolverAudit.kt",
);
const SWIFT_AUDIT = path.join(ROOT, "ios/Internal/IgnoredResolverAudit.swift");

const ANSWERED =
    "NativeRegistry: {resolver} answers '{key}' for {field}, a value the SDK always supplies itself; " +
    "the SDK uses its own. To use your resolver, have it answer 'custom' and select Custom for {field}.";
const THREW =
    "NativeRegistry: {resolver} threw {failure} when asked for '{key}' ({field}); " +
    "the SDK uses its own and continues. A resolver should return null for keys it doesn't serve.";

/** The text of a function's body: from its declaration to the next blank line. */
function functionText(source, declaration) {
    const start = source.indexOf(declaration);
    if (start < 0) {
        throw new Error(`"${declaration}" not found`);
    }
    const end = source.indexOf("\n\n", start);
    return source.slice(start, end < 0 ? source.length : end);
}

/** Joins the string literals of `text`, with each interpolation written as `{name}`. */
function message(text) {
    const literals = [...text.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((match) => match[1]);
    return literals
        .join("")
        .replace(/\$\{(\w+)\}/g, "{$1}")
        .replace(/\$(\w+)/g, "{$1}")
        .replace(/\\\((\w+)\)/g, "{$1}");
}

describe("ignored-resolver warning parity", () => {
    const kotlin = fs.readFileSync(KOTLIN_AUDIT, "utf8");
    const swift = fs.readFileSync(SWIFT_AUDIT, "utf8");

    it("Android says what the contract says when an app resolver answers a value the SDK owns", () => {
        expect(message(functionText(kotlin, "private fun answeredMessage("))).toBe(ANSWERED);
    });

    it("iOS says exactly what Android says", () => {
        expect(message(functionText(swift, "private func answeredMessage("))).toBe(ANSWERED);
    });

    // iOS resolvers can't throw, so only Android reports a failing resolver.
    it("Android reports a throwing resolver by type only", () => {
        expect(message(functionText(kotlin, "private fun threwMessage("))).toBe(THREW);
    });
});
