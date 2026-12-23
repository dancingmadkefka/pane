package io.github.dancingmadkefka.panewidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EstimateAndLayoutTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private val day = 24 * hour

    /** One busy evening: 30% used in 16.33h of a 7d window. */
    private fun burst(vararg rates: Pair<String, Burn>) =
        Progress("Weekly", 30.0, 100.0, now + 7 * day - (16.33 * hour).toLong(), 7 * day, mapOf(*rates))

    @Test fun withoutRatesUsesTheWindowAverage() {
        val est = estimatePace(burst(), now)
        assertEquals("🔥 1d 14h (avg)", est.note)
        assertEquals("🔥1d14h", est.shortNote)
        assertEquals(PaceTone.DANGER, est.tone)
    }

    @Test fun idleAccountIsCalmButKeepsTheAverage() {
        val est = estimatePace(burst("smart" to Burn("6h", 0.0, 6.0, true)), now)
        assertEquals("Idle 6h00m · avg 1d14h", est.note)
        assertEquals(PaceTone.CALM, est.tone)
    }

    @Test fun selectedSpanDecidesTheForecast() {
        // 152h left: 0.2%/h ends at 60%, 1%/h runs out after 70h.
        val l = burst("24h" to Burn("24h", 0.2, 24.0, false), "6h" to Burn("6h", 1.0, 6.0, false))
        assertEquals("", estimatePace(l, now, RateSpan.H24).note)
        assertEquals("🔥 2d 22h (6h)", estimatePace(l, now, RateSpan.H6).note)
        assertEquals("🔥 1d 14h (avg)", estimatePace(l, now, RateSpan.D3).note)
        assertEquals("🔥 1d 14h (avg)", estimatePace(l, now, RateSpan.WINDOW).note)
    }

    @Test fun parsesBurnRates() {
        val json = """[{"providerId":"codex","displayName":"Codex","lines":[
            {"type":"progress","label":"Weekly","used":30,"limit":100,"burnRates":{
              "smart":{"span":"24h","percentPerHour":0.5,"hours":23.8,"idle":false},"6h":{"span":"6h"}}},
            {"type":"progress","label":"Old","used":30,"limit":100}]}]"""
        val lines = parseUsage(json, now).providers.single().lines.map { it as Progress }
        assertEquals(mapOf("smart" to Burn("24h", 0.5, 23.8, false)), lines[0].burnRates)
        assertTrue(lines[1].burnRates.isEmpty())
    }

    @Test fun headlinePrefersFullestThenSoonestReset() {
        fun pick(vararg l: Progress) = headlineProgress(Provider("x", "x", "x", null, null, "ok", false, l.toList()))?.label
        val late = Progress("late", 50.0, 100.0, now + 2 * day, null)
        val soon = Progress("soon", 50.0, 100.0, now + day, null)
        assertEquals("soon", pick(late, soon))
        assertEquals("full", pick(soon, Progress("full", 60.0, 100.0, null, null)))
    }

    @Test fun widgetConfigPersistsOrderDetailAndSpan() {
        val cfg = WidgetConfig(
            order = listOf("codex@2", "claude"),
            providers = mapOf(
                "claude" to ProviderLayout(CardDetail.FULL, CardSpan.WIDE),
                "deepseek" to ProviderLayout(CardDetail.HIDDEN, CardSpan.AUTO),
                "zai" to ProviderLayout(CardDetail.MINIMAL, CardSpan.HALF),
            ),
            rateSpan = RateSpan.H24,
            gridMode = GridMode.TWO,
            hideEmptyCapacity = false,
            nicknames = mapOf("codex@2" to "Alex"),
        )
        val round = WidgetConfig.fromJson(cfg.toJson())
        assertEquals(cfg, round)
    }

    @Test fun nicknameReplacesTheAutomaticName() {
        val p = Provider("codex", "codex", "Codex", "smith.alex10", null, "ok", false, emptyList())
        val named = WidgetConfig().withNickname("codex", "  Alex ")
        assertEquals("smith", WidgetConfig().accountName(p))
        assertEquals("Alex", named.accountName(p))
        assertEquals("smith", named.accountName(p.copy(id = "codex@2")))
        assertEquals("smith", named.withNickname("codex", " ").accountName(p))
        // Settings saved before nicknames existed still load.
        assertEquals(WidgetConfig(), WidgetConfig.fromJson("""{"order":[]}"""))
    }

    @Test fun widgetConfigOrdersHidesAndMovesProviders() {
        fun item(id: String) = DisplayItem(Provider(id, id.substringBefore('@'), id, null, null, "ok", false, emptyList()), null)
        val items = listOf(item("claude"), item("codex"), item("zai"))
        val cfg = WidgetConfig()
            .move(listOf("claude", "codex", "zai"), "zai", -1)
            .withProvider("codex", ProviderLayout(CardDetail.HIDDEN))
        assertEquals(listOf("claude", "zai", "codex"), cfg.ordered(items).map { it.provider.id })
        assertEquals(listOf("claude", "zai"), cfg.visible(items).map { it.provider.id })
    }

    @Test fun displayHelpersHandleDuplicatesCapacityAndAccounts() {
        val labels = lineDisplayLabels(listOf(
            Progress("TOKENS_LIMIT", 0.0, 100.0, null, null),
            Progress("TOKENS_LIMIT", 55.0, 100.0, null, null),
            Progress("Web Searches", 0.0, 100.0, null, null),
        ))
        assertEquals(listOf("Token limit 1", "Token limit 2", "Web Searches"), labels)
        assertTrue(isEmptyCapacity(TextLine("Weekly capacity", "collecting…")))
        assertTrue(isEmptyCapacity(TextLine("Weekly capacity", "Loading...")))
        assertFalse(isEmptyCapacity(TextLine("Weekly capacity", "≈ $420 · 800M tokens")))
        assertEquals("alex", shortAccount("alex.smith10"))
        assertEquals("sam", shortAccount("sam42"))
        assertEquals("12345", shortAccount("12345"))
        assertEquals(null, shortAccount(" "))
        assertEquals("PAYG", shortPlanLabel("Pay as you go"))
        assertEquals("NO CREDIT", shortPlanLabel("Out of credit"))
        assertEquals("GLM LITE", shortPlanLabel("GLM Coding Lite"))
        assertEquals("MAX", shortPlanLabel("max"))
    }
}
