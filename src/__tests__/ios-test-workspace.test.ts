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

// Guard for the iOS unit-test workspace's XcodeGen spec, `ios/project.yml`.
//
// The spec lists the framework target's sources one by one, the same entries as `Package.swift`'s
// `sources`, instead of taking the whole `ios/` folder (`path: .`). With `path: .`, XcodeGen 2.47.0 and
// later leave the SDK's own folders out of the generated project, and the native test build fails with
// "Build input files cannot be found"; 2.46.0 and earlier only build it with `createIntermediateGroups`
// on, which the explicit list keeps. `spm-manifest.test.ts` already fails when a Swift file under `ios/`
// is missing from `Package.swift`, so holding the two lists equal keeps the test workspace complete too.
//
// Fix on failure: give the `RNIdsvrHaapiSdk` target in `ios/project.yml` one `- path:` entry per
// `Package.swift` source.

import * as fs from "fs";
import * as path from "path";

const ROOT = path.resolve(__dirname, "..", "..");

function packageSwiftSources() {
    const manifest = fs.readFileSync(path.join(ROOT, "Package.swift"), "utf8");
    const list = manifest.match(/sources:\s*\[([\s\S]*?)\]/);
    return list ? Array.from(list[1].matchAll(/"([^"]+)"/g), (m) => m[1]) : [];
}

function frameworkSources() {
    const spec = fs.readFileSync(path.join(ROOT, "ios", "project.yml"), "utf8");
    const target = spec.match(/^ {2}RNIdsvrHaapiSdk:\n([\s\S]*?)(?=^ {2}\S)/m);
    const sources = target ? target[1].match(/^ {4}sources:\n((?: {6}.*\n| {8}.*\n)*)/m) : null;
    return sources ? Array.from(sources[1].matchAll(/^ {6}- path: (.+)$/gm), (m) => m[1].trim()) : [];
}

describe("ios/project.yml, the iOS unit-test workspace's XcodeGen spec", () => {
    test("builds the framework from exactly the sources Package.swift lists", () => {
        const expected = packageSwiftSources();

        expect(expected.length).toBeGreaterThan(0);
        expect(frameworkSources().slice().sort()).toEqual(expected.slice().sort());
    });
});
