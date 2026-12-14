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
package se.curity.identityserver.haapi.reactnative.sdk.representations

import io.mockk.every
import io.mockk.mockk
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.curity.identityserver.haapi.android.sdk.models.Message
import se.curity.identityserver.haapi.android.sdk.models.actions.FormField

// Form-field converter tests (HSRN-67)
//
// `convertFormField` must carry `isRequired`, `minLength` and `maxLength`
// from the native field. Cross-platform mirror of the iOS
// `MappingActionTests.swift`: both read the same `__fixtures__/form-fields.json`
// variants and expect the same Record values.

class MappingActionTest {
    // region Fixture loader (shared __fixtures__/form-fields.json)

    /**
     * Build a native [FormField] test double from the named wire-format variant.
     *
     * The `FormField` subclasses' constructors are Kotlin-source `internal` to
     * the HAAPI SDK module, so MockK stubs the getters the converter reads
     * (the convention in `android/CLAUDE.md`'s "Test Dependencies" block).
     * `required` is the wire key behind `isRequired`; every variant states it.
     */
    private fun formField(variant: String): FormField {
        val stream =
            requireNotNull(
                MappingActionTest::class.java.getResourceAsStream("/form-fields.json"),
            ) {
                "form-fields.json missing from the test classpath — check " +
                    "`android/build.gradle::sourceSets.test.resources.srcDirs`."
            }
        val raw = JSONObject(stream.bufferedReader().use { it.readText() }).getJSONObject(variant)
        val min = if (raw.has("minLength")) raw.getInt("minLength") else null
        val max = if (raw.has("maxLength")) raw.getInt("maxLength") else null

        val field: FormField =
            when (val type = raw.getString("type")) {
                "text" -> {
                    mockk<FormField.Text> {
                        every { kind } returns null
                        every { minLength } returns min
                        every { maxLength } returns max
                    }
                }

                "username" -> {
                    mockk<FormField.Username> {
                        every { minLength } returns min
                        every { maxLength } returns max
                    }
                }

                "password" -> {
                    mockk<FormField.Password> {
                        every { minLength } returns min
                        every { maxLength } returns max
                    }
                }

                "hidden" -> {
                    mockk<FormField.Hidden>()
                }

                "select" -> {
                    val wireOptions = raw.getJSONArray("options")
                    val nativeOptions =
                        (0 until wireOptions.length()).map { i ->
                            val option = wireOptions.getJSONObject(i)
                            val label = mockk<Message> { every { literal } returns option.getString("label") }
                            FormField.Select.Option(label, option.getString("value"), option.getBoolean("selected"))
                        }
                    mockk<FormField.Select> { every { options } returns nativeOptions }
                }

                "checkbox" -> {
                    mockk<FormField.Checkbox> {
                        every { checked } returns raw.getBoolean("checked")
                        every { readonly } returns raw.getBoolean("readonly")
                    }
                }

                "context" -> {
                    mockk<FormField.Context>()
                }

                else -> {
                    error("form-field fixture '$variant' has unknown type '$type'")
                }
            }
        every { field.name } returns raw.getString("name")
        every { field.value } returns if (raw.has("value")) raw.getString("value") else null
        every { field.label } returns null
        every { field.placeholder } returns null
        every { field.isRequired } returns raw.getBoolean("required")
        return field
    }

    private fun convert(variant: String): RNFormFieldRecord = HaapiResponseMapper().convertFormField(formField(variant))

    // endregion

    // region Text-like fields (carry length bounds)

    @Test
    fun convertFormFieldTextOptionalBoundedCarriesOptionalAndBounds() {
        val record = convert("textOptionalBounded")

        assertEquals(RNFormFieldType.TEXT, record.fieldType)
        assertEquals("nickname", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertEquals(2.0, record.minLength)
        assertEquals(32.0, record.maxLength)
    }

    @Test
    fun convertFormFieldTextRequiredUnboundedCarriesRequiredWithoutBounds() {
        val record = convert("textRequiredUnbounded")

        assertEquals(RNFormFieldType.TEXT, record.fieldType)
        assertEquals("email", record.name)
        assertTrue(record.isRequired)
        assertNull("Absent native minLength must yield null", record.minLength)
        assertNull("Absent native maxLength must yield null", record.maxLength)
    }

    @Test
    fun convertFormFieldUsernameOptionalBoundedCarriesOptionalAndBounds() {
        val record = convert("usernameOptionalBounded")

        assertEquals(RNFormFieldType.USERNAME, record.fieldType)
        assertEquals("userName", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertEquals(3.0, record.minLength)
        assertEquals(64.0, record.maxLength)
    }

    @Test
    fun convertFormFieldPasswordOptionalMinOnlyCarriesOptionalAndMinOnly() {
        val record = convert("passwordOptionalMinOnly")

        assertEquals(RNFormFieldType.PASSWORD, record.fieldType)
        assertEquals("password", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertEquals(8.0, record.minLength)
        assertNull("Absent native maxLength must yield null", record.maxLength)
    }

    // endregion

    // region Other fields (no length bounds in the native model)

    @Test
    fun convertFormFieldHiddenOptionalCarriesOptional() {
        val record = convert("hiddenOptional")

        assertEquals(RNFormFieldType.HIDDEN, record.fieldType)
        assertEquals("state", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertNull(record.minLength)
        assertNull(record.maxLength)
    }

    @Test
    fun convertFormFieldSelectOptionalCarriesOptional() {
        val record = convert("selectOptional")

        assertEquals(RNFormFieldType.SELECT, record.fieldType)
        assertEquals("country", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertNull(record.minLength)
        assertNull(record.maxLength)
    }

    @Test
    fun convertFormFieldCheckboxOptionalCarriesOptional() {
        val record = convert("checkboxOptional")

        assertEquals(RNFormFieldType.CHECKBOX, record.fieldType)
        assertEquals("rememberMe", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertNull(record.minLength)
        assertNull(record.maxLength)
    }

    @Test
    fun convertFormFieldContextOptionalCarriesOptional() {
        val record = convert("contextOptional")

        assertEquals(RNFormFieldType.CONTEXT, record.fieldType)
        assertEquals("_context", record.name)
        assertFalse("Optional native field must not cross as required", record.isRequired)
        assertNull(record.minLength)
        assertNull(record.maxLength)
    }

    // endregion
}
