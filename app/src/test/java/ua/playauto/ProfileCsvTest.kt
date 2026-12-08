package ua.playauto

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileCsvTest {
    @Test fun quotesTextWithoutFlatteningUnicodeOrNewlines() {
        assertEquals("\"АЗС, \"\"Київ\"\"\r\nрядок\"", profileCsvText("АЗС, \"Київ\"\r\nрядок"))
        assertEquals("\"\"", profileCsvText(""))
    }

    @Test fun protectsFormulaPrefixesEvenAfterWhitespace() {
        for (value in listOf("=1+2", "+42", "-12", "@SUM(1)", " \uFEFF\t=2", "\ntext", "＝1")) {
            assertEquals("\"'$value\"", profileCsvText(value))
        }
        assertEquals("\"Fuel = 42\"", profileCsvText("Fuel = 42"))
    }
}
