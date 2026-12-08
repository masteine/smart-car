package ua.playauto

import org.junit.Assert.*
import org.junit.Test

class ReceiptParserTest {
    @Test fun `synthetic examples cover five networks and a generic station`() {
        data class Example(val name: String, val station: String, val liters: String, val price: String, val paid: String,
                           val type: String, val currency: String = "UAH", val discount: String? = null)
        val examples = listOf(
            Example("okko", "OKKO", "20.5", "80", "1600", "А-95", discount = "40"),
            Example("wog", "WOG", "29.5", "80", "2300", "ДП", discount = "60"),
            Example("upg", "UPG", "10", "79", "790", "А-100"),
            Example("socar", "SOCAR", "25", "78", "1880", "А-95", discount = "20"),
            Example("brsm", "BRSM", "30", "35", "1050", "LPG"),
            Example("other", "North Road", "10", "1.85", "18.5", "ДП", "EUR")
        )
        examples.forEach { example ->
            val text = requireNotNull(javaClass.getResource("/receipts/${example.name}.txt")).readText()
            val parsed = ReceiptParser.parse(text)
            assertEquals(example.name, example.station, parsed.station)
            assertEquals(example.name, example.liters, parsed.liters)
            assertEquals(example.name, example.price, parsed.nominalPrice)
            assertEquals(example.name, example.paid, parsed.paid)
            assertEquals(example.name, example.type, parsed.fuelType)
            assertEquals(example.name, example.currency, parsed.currency)
            assertEquals(example.name, example.discount, parsed.discount)
            assertNotNull(example.name, parsed.date)
            assertNotNull(example.name, parsed.time)
            if (example.name == "socar") {
                assertEquals("50", parsed.bonus)
                assertTrue(parsed.warnings.any { it.contains("лише після врахування бонусів") })
            } else {
                assertNull(parsed.bonus)
                assertTrue("${example.name}: ${parsed.warnings}", parsed.warnings.isEmpty())
            }
        }
    }

    @Test fun `missing fields stay null instead of becoming zero or defaults`() {
        val draft = ReceiptParser.parse("Неякісне зображення\n17.13.2026\n99:99\nсума без знижки 2500")
        assertNull(draft.date)
        assertNull(draft.time)
        assertNull(draft.station)
        assertNull(draft.liters)
        assertNull(draft.nominalPrice)
        assertNull(draft.paid)
        assertNull(draft.discount)
        assertNull(draft.currency)
        assertTrue(draft.warnings.any { it.contains("сплачена сума") })
    }

    @Test fun `conflicting explicit values are not silently resolved`() {
        val draft = ReceiptParser.parse("OKKO\nWOG\nКількість 20л\nКількість 25л\nДо сплати 100 грн\nСплачено 200 грн")
        assertNull(draft.station)
        assertNull(draft.liters)
        assertNull(draft.paid)
        assertEquals(3, draft.warnings.count { it.startsWith("Кілька різних") })
    }

    @Test fun `explicit paid amount outranks gross and arithmetic discrepancy is visible`() {
        val text = "АЗС: Тест\nА-95\n20 л\nЦіна: 80 грн\nСума без знижки 1600 грн\nЗнижка 40 грн\nРазом 1600 грн\nСплачено 1500 грн"
        val parsed = ReceiptParser.parse(text)
        assertEquals("1500", parsed.paid)
        assertTrue(parsed.warnings.any { it.startsWith("Розбіжність") })
        assertEquals("40", parsed.discount)
    }

    @Test fun `adjacent line values and explicit zero payment are accepted`() {
        val parsed = ReceiptParser.parse("Station: Test\nVolume\n10 liters\nPrice\n1.10 EUR\nDiscount\n11,00 EUR\nPaid\n0 EUR")
        assertEquals("10", parsed.liters)
        assertEquals("1.1", parsed.nominalPrice)
        assertEquals("11", parsed.discount)
        assertEquals("0", parsed.paid)
        assertEquals("EUR", parsed.currency)
        assertFalse(parsed.warnings.any { it.startsWith("Розбіжність") })
    }

    @Test fun `do not infer UAH from station or confuse taxes and paid amount`() {
        val parsed = ReceiptParser.parse("ОККО\n20 л\nПДВ 200\nГотівкою 1000\nРешта 100\nНараховано бонусів 123")
        assertEquals("OKKO", parsed.station)
        assertNull(parsed.currency)
        assertNull(parsed.paid)
        assertNull(parsed.bonus)
    }

    @Test fun `fiscal quantity row and rounded amount due have precedence over sum and payment method`() {
        val parsed = ReceiptParser.parse("АЗК: Тест\nБензин А-95\n20,000 л × 79,23\nСУМА 1584,60 грн\nПДВ 264,10 грн\nГОТІВКА 1600 грн\nРЕШТА 15 грн\nЗаокруглення 0,40\nДо сплати 1585,00 грн")
        assertEquals("20", parsed.liters)
        assertEquals("79.23", parsed.nominalPrice)
        assertEquals("1585", parsed.paid)
        assertTrue(parsed.warnings.any { it.startsWith("Розбіжність") })
    }

    @Test fun `refund amounts are not made positive but signed discount is allowed`() {
        val parsed = ReceiptParser.parse("Сплачено −100,00 грн\nЗнижка -20,00 грн")
        assertNull(parsed.paid)
        assertEquals("20", parsed.discount)
    }

    @Test fun `BRSM token includes isolated Latin and Cyrillic OCR lookalikes`() {
        listOf("БРСМ", "BRSM", "BPCM", "ВРCM").forEach { token ->
            assertEquals(token, "BRSM", ReceiptParser.parse("$token\nГаз").station)
        }
        assertNull(ReceiptParser.parse("ABPCM\nГаз").station)
        assertNull(ReceiptParser.parse("BPCM7\nГаз").station)
    }
}
