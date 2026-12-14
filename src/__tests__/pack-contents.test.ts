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

// CI guard (HSRN-000): the published npm tarball must ship every
// consumer-critical file.
//
// An early `1.0.0` was published WITHOUT `app.plugin.js` / `plugin/` /
// `tsconfig.json`. Consumers that list the SDK by package name in
// `expo.plugins` then hit `ERR_MODULE_NOT_FOUND` at `expo prebuild`: with no
// `app.plugin.js`, Expo falls back to loading the package `main`
// (`build/index.js`), whose ESM/extensionless imports Node's loader rejects.
//
// This test packs the tarball exactly as `npm publish` would and asserts the
// files are present, so such an artifact can never be published green again.
// It runs in the `Lint & Tests` CI stage (`npm run test`), which gates the
// artifact + publish stages.

import { execFileSync } from "node:child_process";
import * as path from "path";

const ROOT = path.resolve(__dirname, "..", "..");

// Files a consumer needs at install time:
//   app.plugin.js + plugin/   — the SPM-embed Expo config plugin (HSRN-28)
//   tsconfig.json             — the prepare-time `tsc` build needs it on
//                               git-dep installs (fe6b633)
//   build/index.js            — package `main`
//   expo-module.config.json   — autolinking discovery
//   ios podspec / android gradle — native bridge build inputs
//   Package.swift             — the Swift package manifest Expo's Swift
//                               Package Manager mode builds the iOS bridge from
const REQUIRED_FILES = [
    "app.plugin.js",
    "plugin/withHaapiSpmEmbed.js",
    "tsconfig.json",
    "build/index.js",
    "expo-module.config.json",
    "ios/IdsvrHaapiReactNativeSdk.podspec",
    "android/build.gradle",
    "android/consumer-rules.pro",
    "Package.swift",
];

function packedFilePaths(): string[] {
    // --dry-run: list only, write no tarball.
    // --ignore-scripts: don't re-run `prepare` (build/ already exists after
    //   install); keeps the guard fast and side-effect free.
    const raw = execFileSync(
        "npm",
        ["pack", "--dry-run", "--json", "--ignore-scripts"],
        { encoding: "utf8", cwd: ROOT }
    );
    // npm 10 (Node 22) runs `prepare` despite --ignore-scripts and prints its
    // output ahead of the JSON report; skip to the report's opening bracket.
    const start = raw.search(/^\[\s*$/m);
    const report = JSON.parse(start > 0 ? raw.slice(start) : raw);
    const entry = Array.isArray(report) ? report[0] : report;
    return entry.files.map((f: { path: string }) => f.path);
}

// Directories that must never reach a consumer. `.npmignore` is a *blocklist*, so a new
// top-level directory ships by default unless someone remembers to exclude it — HSRN-27 added
// `e2e/` (Maestro flows + lane runner) and very nearly shipped ~19k lines of test infrastructure
// on that default. The allowlist below cannot catch that: asserting required files are present
// says nothing about what else came along.
//
// `example/` matters most. The demo app registers a URLSession/HttpURLConnection resolver that
// accepts **any** server trust, so it can reach a local Identity Server over a self-signed
// certificate. That is correct for a demo and indefensible in a shipped package, and the only
// thing keeping it out is an `.npmignore` line.
// Native test trees too: `.npmignore` excludes them, and this is the lock that keeps it so.
// `ios/PrivacyInfo.xcprivacy` is the app-level manifest React Native's `pod install` writes for the
// iOS test workspace, declaring React Native and Expo API use. It shipped in every tarball up to 1.2.0,
// and Expo's SPM mode bundled it into apps under the SDK's name (HSRN-71).
const FORBIDDEN_PREFIXES = [
    "example/",
    "e2e/",
    "specs/",
    "server/",
    "configs/",
    "android/src/test/",
    "android/src/androidTest/",
    "ios/Tests/",
    "ios/PrivacyInfo.xcprivacy",
];

describe("npm tarball excludes development-only trees (HSRN-27 guard)", () => {
    let paths: string[];
    beforeAll(() => {
        paths = packedFilePaths();
    });

    test.each(FORBIDDEN_PREFIXES)("tarball excludes %s", (prefix) => {
        expect(paths.filter((p) => p.startsWith(prefix))).toEqual([]);
    });

    test("tarball ships no test files", () => {
        // Tests import fixtures and dev-only helpers; shipping them enlarges the package and
        // drags `__tests__` paths into consumers' module resolution for no benefit.
        const tests = paths.filter(
            (p) =>
                p.includes("__tests__/") ||
                p.endsWith(".test.ts") ||
                p.endsWith(".test.js")
        );
        expect(tests).toEqual([]);
    });

    test("tarball ships only files git tracks, plus the generated build/ output", () => {
        // The release stage's `scripts/publish-contents.js check-npm` refuses any other entry and
        // deletes the tarball; this runs the same rule on every CI build, not first on a release.
        const tracked = new Set(
            execFileSync("git", ["ls-files", "-z"], { encoding: "utf8", cwd: ROOT }).split("\0")
        );
        expect(paths.filter((p) => !tracked.has(p) && !p.startsWith("build/"))).toEqual([]);
    });
});

describe("npm tarball ships every consumer-critical file (HSRN-000 guard)", () => {
    // Pack inside beforeAll, not at describe scope: running the blocking
    // `npm pack` subprocess during Jest's collection phase would surface a
    // failure as an opaque suite-level collection error (no Jest timeout
    // applies). In beforeAll it becomes a proper failing test.
    let paths: string[];
    beforeAll(() => {
        paths = packedFilePaths();
    });

    test.each(REQUIRED_FILES)("tarball includes %s", (file) => {
        expect(paths).toContain(file);
    });

    test("the root Package.swift is the tarball's only Swift package manifest", () => {
        // A second manifest (the old `ios/Package.swift`) would leave Expo's tooling, or a reader,
        // to guess which one declares the module.
        expect(paths.filter((p) => p === "Package.swift" || p.endsWith("/Package.swift"))).toEqual(["Package.swift"]);
    });
});
