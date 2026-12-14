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
import Foundation
import XCTest
import IdsvrHaapiSdk
@testable import RNIdsvrHaapiSdk

// MARK: - Form-field converter tests (HSRN-67)
//
// `convertFormField` must carry `isRequired`, `minLength` and `maxLength`
// from the native field. Cross-platform mirror of the Android
// `MappingActionTest.kt`: both read the same `__fixtures__/form-fields.json`
// variants and expect the same Record values.

// MARK: - Fixture loader (shared __fixtures__/form-fields.json)

private final class FormFieldFixturesBundleAnchor {}

private enum FormFieldFixtures {
    // Loaded once and never mutated; `nonisolated(unsafe)` is the Swift 6
    // pattern for read-once-then-immutable test data.
    nonisolated(unsafe) private static let raw: [String: Any] = {
        guard let url = Bundle(for: FormFieldFixturesBundleAnchor.self)
            .url(forResource: "form-fields", withExtension: "json")
        else {
            fatalError(
                "form-fields.json missing from RNIdsvrHaapiSdkTests bundle — " +
                "check `ios/project.yml` Resources entry on the test target."
            )
        }
        guard let data = try? Data(contentsOf: url),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else {
            fatalError("form-fields.json unreadable or malformed at \(url.path)")
        }
        return json
    }()

    /// Builds a real native `FormField` by decoding the named wire-format
    /// variant through the SDK's own `FormActionModel` decoder.
    static func field(_ key: String) throws -> any FormField {
        guard let variant = raw[key] else {
            fatalError("form-field fixture '\(key)' missing in form-fields.json")
        }
        let model: [String: Any] = [
            "type": "form",
            "method": "POST",
            "href": "/authn/authenticate",
            "fields": [variant]
        ]
        let data = try JSONSerialization.data(withJSONObject: model)
        let fields = try JSONDecoder().decode(FormActionModel.self, from: data).fields
        guard fields.count == 1 else {
            fatalError("form-field fixture '\(key)' decoded to \(fields.count) fields, expected 1")
        }
        return fields[0]
    }
}

// MARK: - Tests

final class MappingActionTests: XCTestCase {

    private func convert(_ key: String) throws -> RNFormFieldRecord {
        HaapiResponseMapper().convertFormField(try FormFieldFixtures.field(key))
    }

    // MARK: - Text-like fields (carry length bounds)

    func testConvertFormField_textOptionalBounded_carriesOptionalAndBounds() throws {
        let record = try convert("textOptionalBounded")

        XCTAssertEqual(record.fieldType, .text)
        XCTAssertEqual(record.name, "nickname")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertEqual(record.minLength, 2)
        XCTAssertEqual(record.maxLength, 32)
    }

    func testConvertFormField_textRequiredUnbounded_carriesRequiredWithoutBounds() throws {
        let record = try convert("textRequiredUnbounded")

        XCTAssertEqual(record.fieldType, .text)
        XCTAssertEqual(record.name, "email")
        XCTAssertTrue(record.isRequired)
        XCTAssertNil(record.minLength, "Absent native minLength must yield nil")
        XCTAssertNil(record.maxLength, "Absent native maxLength must yield nil")
    }

    func testConvertFormField_usernameOptionalBounded_carriesOptionalAndBounds() throws {
        let record = try convert("usernameOptionalBounded")

        XCTAssertEqual(record.fieldType, .username)
        XCTAssertEqual(record.name, "userName")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertEqual(record.minLength, 3)
        XCTAssertEqual(record.maxLength, 64)
    }

    func testConvertFormField_passwordOptionalMinOnly_carriesOptionalAndMinOnly() throws {
        let record = try convert("passwordOptionalMinOnly")

        XCTAssertEqual(record.fieldType, .password)
        XCTAssertEqual(record.name, "password")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertEqual(record.minLength, 8)
        XCTAssertNil(record.maxLength, "Absent native maxLength must yield nil")
    }

    // MARK: - Other fields (no length bounds in the native model)

    func testConvertFormField_hiddenOptional_carriesOptional() throws {
        let record = try convert("hiddenOptional")

        XCTAssertEqual(record.fieldType, .hidden)
        XCTAssertEqual(record.name, "state")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertNil(record.minLength)
        XCTAssertNil(record.maxLength)
    }

    func testConvertFormField_selectOptional_carriesOptional() throws {
        let record = try convert("selectOptional")

        XCTAssertEqual(record.fieldType, .select)
        XCTAssertEqual(record.name, "country")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertNil(record.minLength)
        XCTAssertNil(record.maxLength)
    }

    func testConvertFormField_checkboxOptional_carriesOptional() throws {
        let record = try convert("checkboxOptional")

        XCTAssertEqual(record.fieldType, .checkbox)
        XCTAssertEqual(record.name, "rememberMe")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertNil(record.minLength)
        XCTAssertNil(record.maxLength)
    }

    func testConvertFormField_contextOptional_carriesOptional() throws {
        let record = try convert("contextOptional")

        XCTAssertEqual(record.fieldType, .context)
        XCTAssertEqual(record.name, "_context")
        XCTAssertFalse(record.isRequired, "Optional native field must not cross as required")
        XCTAssertNil(record.minLength)
        XCTAssertNil(record.maxLength)
    }
}
