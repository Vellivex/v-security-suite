// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerOfficeUiTest {
    @get:Rule val ui = createComposeRule()
    private val drafts = mutableListOf<String>()
    private val data = MemoryBook()

    private class MemoryBook : OfficeStorage {
        override val store = UUID.randomUUID().toString()
        var available = true
        var book = OfficeBook()
        override fun active() = available
        override suspend fun read(): OfficeBook {
            check(available)
            return book
        }
        override suspend fun save(before: OfficeBook, after: OfficeBook) {
            check(available && book == before)
            book = OfficeBook.decode(after.encode())
        }
    }

    private fun start(business: Boolean, chat: Boolean = true) {
        ui.setContent {
            VxTheme {
                val scope = rememberCoroutineScope()
                val callback: ((String) -> Unit)? = if (chat) ({ preview: String -> drafts.add(preview) }) else null
                val state = remember { OfficeState(data, scope, business, {}, callback) }
                OfficeDialogBody(state)
            }
        }
        ui.waitForIdle()
    }
    private fun tap(tag: String) = ui.onNodeWithTag("office_" + tag).performScrollTo().performClick()
    private fun text(tag: String, value: String) =
        ui.onNodeWithTag("office_" + tag).performScrollTo().performTextReplacement(value)

    @Test fun budgetPaymentAddsExactlyOneExpenseAndSharesOnlyReviewedTotals() {
        start(false)
        tap("quick_Budget")
        ui.onNodeWithTag("office_save").assertIsNotEnabled()
        text("title", "Food")
        text("amount", "30.00")
        text("note", "My private note")
        tap("save")
        ui.onNodeWithText("Add bill").performScrollTo().performClick()
        text("title", "Private shop")
        text("amount", "3.25")
        tap("save")
        tap("pay_bill")
        ui.runOnIdle { assertEquals(2, data.book.rows.size) }
        tap("confirm_paid")
        ui.runOnIdle {
            assertEquals(3, data.book.rows.size)
            assertEquals(325L, data.book.rows.single { it.kind == OfficeKind.Expense }.pence)
        }
        ui.onNodeWithText("Back").performClick()
        ui.onNodeWithText("Food").performScrollTo().performClick()
        tap("preview")
        ui.runOnIdle { assertTrue(drafts.isEmpty()) }
        tap("to_draft")
        ui.runOnIdle {
            val reviewed = drafts.single()
            assertTrue(reviewed.contains("£26.75 left"))
            assertFalse(reviewed.contains("Private shop") || reviewed.contains("My private note"))
        }
    }

    @Test fun numberedInvoiceConversionAndPrivateExportPreviewNeverShareAutomatically() {
        start(true, chat = false)
        tap("quick_Quote")
        text("title", "Lighting")
        text("customer", "Example customer")
        text("issuer", "Example firm")
        text("desc_0", "Lamp")
        text("qty_0", "2")
        text("rate_0", "12.34")
        text("note", "Secret detail")
        tap("save")
        tap("convert")
        tap("save")
        ui.runOnIdle {
            assertEquals(2, data.book.rows.size)
            val invoice = data.book.rows.single { it.kind == OfficeKind.Invoice }
            assertEquals("INV-00002", invoice.reference)
            assertEquals("", invoice.note)
            assertEquals(2468L, invoice.total)
        }
        tap("export")
        ui.onNodeWithTag("office_select_pdf").assertExists()
        ui.onNodeWithText("Secret detail").assertDoesNotExist()
        ui.onNodeWithText("Back").performClick()
        tap("preview")
        ui.onNodeWithTag("office_to_draft").assertDoesNotExist()
        ui.runOnIdle { assertTrue(drafts.isEmpty()) }
    }

    @Test fun editedOrRetiredRecordCannotBeUsedThroughAnOldPreview() {
        val row = OfficeEntry(OfficeKind.Reply, "Hello", message = "Welcome")
        data.book = OfficeBook(listOf(row))
        start(true)
        ui.onNodeWithText("Hello").performScrollTo().performClick()
        tap("preview")
        ui.runOnIdle { data.book = data.book.change(row, row.copy(message = "Changed")) }
        tap("to_draft")
        ui.runOnIdle { assertTrue(drafts.isEmpty()); data.available = false }
        tap("to_draft")
        ui.runOnIdle { assertTrue(drafts.isEmpty()) }
    }
}
